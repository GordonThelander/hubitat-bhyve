/**
 *  B-hyve Connector
 *
 *  Cloud connector for Orbit b-hyve sprinkler timers. Logs in to the b-hyve cloud,
 *  holds one websocket for live state, and creates a child device per zone.
 *  Zone control and state both ride the websocket, so the flaky local Bluetooth
 *  path the phone app prefers is never used.
 *
 *  Version 1.0.4
 *
 *  Copyright 2026 Gordon Thelander. Licensed under the Apache License, Version 2.0:
 *  https://www.apache.org/licenses/LICENSE-2.0 (see LICENSE in the repository).
 */

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

metadata {
    definition(name: "B-hyve Connector", namespace: "gordonthelander", author: "Gordon Thelander") {
        capability "Initialize"
        capability "Refresh"

        attribute "connection", "string"
        attribute "zoneCount", "number"
        attribute "lastEventAt", "string"
        attribute "lastEventType", "string"
        attribute "pendingCommands", "number"
        attribute "socketOpenedAt", "string"
        // Each timer's name as the B-hyve account has it, as JSON {timer id: name}. A rename in the
        // B-hyve app arrives here at the next refresh; zone labels are left as the owner set them.
        attribute "timerNames", "string"

        command "createZoneDevices"
        command "removeZoneDevices"
        command "dumpDeviceJson"
    }
    preferences {
        input name: "email", type: "text", title: "b-hyve email", required: true
        input name: "password", type: "password", title: "b-hyve password", required: true
        input name: "defaultMinutes", type: "number", title: "Default manual run (minutes)", defaultValue: 5
        input name: "maxMinutes", type: "number", title: "Safety cap on a single run (minutes)", defaultValue: 60
        input name: "pingSeconds", type: "number", title: "Platform websocket ping interval (seconds, 0 = off)", defaultValue: 0
        input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: true
    }
}

private String apiHost() { "https://api.orbitbhyve.com" }
private String wsHost()  { "wss://api.orbitbhyve.com/v1/events" }
private String userAgent() {
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/72.0.3626.81 Safari/537.36"
}

void installed() { initialize() }

void updated() {
    log.info "B-hyve Connector updated"
    if (logEnable) runIn(1800, "logsOff")
    initialize()
}

void logsOff() {
    device.updateSetting("logEnable", [value: "false", type: "bool"])
    log.warn "debug logging disabled"
}

void initialize() {
    unschedule()
    state.remove("backoff")
    clearPending()
    closeSocket()
    if (!email || !password) {
        log.error "Set the b-hyve email and password first"
        sendEvent(name: "connection", value: "not configured")
        return
    }
    // Scheduled before the login attempt, so a login that fails now is retried
    // instead of leaving the driver dead until someone presses Initialize.
    runEvery15Minutes("watchdog")
    if (login()) {
        refresh()
        wsConnect()
    } else {
        scheduleReconnect()
    }
}

void uninstalled() {
    closeSocket()
}

// atomicState, not state: webSocketStatus fires asynchronously and can run before
// the calling method's state writes are committed, so a plain state flag reads stale
// and every intentional close schedules a reconnect, which closes again in a loop.
private void closeSocket() {
    atomicState.intentionalClose = true
    try { interfaces.webSocket.close() } catch (e) { }
}

// --- REST ---

private Boolean login() {
    Boolean ok = false
    Map body = [session: [email: email, password: password]]
    try {
        httpPost([
            uri: apiHost(),
            path: "/v1/session",
            contentType: "application/json",
            requestContentType: "application/json",
            headers: ["Accept": "application/json, text/plain, */*", "Referer": apiHost(), "User-Agent": userAgent()],
            body: JsonOutput.toJson(body),
            timeout: 20
        ]) { resp ->
            state.token = resp.data?.orbit_session_token
            state.userId = resp.data?.user_id
            ok = (state.token != null)
        }
    } catch (e) {
        log.error "b-hyve login failed: ${e.message}"
        sendEvent(name: "connection", value: "login failed")
        return false
    }
    if (ok) {
        if (logEnable) log.debug "b-hyve login ok"
    } else {
        log.error "b-hyve login returned no session token"
        sendEvent(name: "connection", value: "login failed")
    }
    return ok
}

private List apiGetDevices() {
    List out = []
    if (!state.token && !login()) return out
    try {
        httpGet([
            uri: apiHost(),
            path: "/v1/devices",
            contentType: "application/json",
            headers: [
                "Accept": "application/json, text/plain, */*",
                "Referer": apiHost(),
                "User-Agent": userAgent(),
                "Orbit-Session-Token": state.token
            ],
            timeout: 20
        ]) { resp -> out = resp.data ?: [] }
    } catch (e) {
        state.fetchOk = false
        Integer code = httpStatusOf(e)
        if (code == 401 || code == 403) {
            log.warn "b-hyve session rejected (${code}), logging in again on the next pass"
            state.token = null
        } else {
            // Transient: keep the token rather than forcing a pointless re-login.
            log.error "b-hyve device fetch failed${code ? " (${code})" : ''}: ${e.message}"
        }
        return []
    }
    state.fetchOk = true
    return out
}

private Integer httpStatusOf(Exception e) {
    Integer code = null
    try { code = e.getResponse()?.getStatus() as Integer } catch (ignored) { }
    if (code == null) { try { code = e.statusCode as Integer } catch (ignored) { } }
    return code
}

void refresh() {
    List devices = apiGetDevices()
    if (state.fetchOk == false) {
        log.warn "b-hyve refresh skipped: the last device fetch failed, keeping last known state"
        return
    }
    Map timers = [:]
    devices.each { d ->
        try {
            if (d.type == "sprinkler_timer") {
                timers[d.id] = [name: d.name, zones: d.zones ?: [], battery: d.battery, status: d.status,
                                connected: d.is_connected, firmware: d.firmware_version]
            }
        } catch (e) {
            // One unreadable record must not stop the rest being discovered.
            log.warn "b-hyve: skipping an unreadable device record: ${e.message}"
        }
    }
    if (!timers) {
        log.warn "b-hyve account returned no sprinkler timers"
        sendEvent(name: "zoneCount", value: 0)
        return
    }
    state.timers = timers
    // Sent only when a name changes, so an unchanged refresh writes no event.
    String names = JsonOutput.toJson(new TreeMap(timers.collectEntries { id, t -> [(id.toString()): (t.name ?: '').toString()] }))
    if (device.currentValue("timerNames") != names) sendEvent(name: "timerNames", value: names)
    Integer zones = 0
    timers.values().each { zones += ((it.zones ?: []).size()) }
    sendEvent(name: "zoneCount", value: zones)
    timers.each { id, t ->
        try {
            pushTimerState(id, t)
            reconcileIdle(id, t)
        } catch (e) {
            log.warn "b-hyve: could not update timer ${id}: ${e.message}"
        }
    }
}

// The timers reach the b-hyve hub over Bluetooth, not WiFi, and a weak link there is
// the usual cause of a command that never arrives. Naming it beats reading raw dBm.
private String linkQualityFor(Integer rssi) {
    if (rssi >= -65) return "good"
    if (rssi >= -75) return "fair"
    return "poor"
}

private Integer asInt(def v) {
    if (v == null) return null
    try { return (v as BigDecimal).intValue() } catch (e) { return null }
}

private void pushTimerState(String deviceId, Map t) {
    Integer rssi = asInt(t.status?.rssi)
    Integer pct = asInt(t.battery?.percent)
    Integer delay = asInt(t.status?.rain_delay)
    (t.zones ?: []).each { z ->
        try {
            def child = getChildDevice(childDni(deviceId, z.station))
            if (!child) return
            if (pct != null) child.sendEvent(name: "battery", value: pct, unit: "%")
            Integer mv = asInt(t.battery?.mv)
            if (mv != null) child.sendEvent(name: "batteryVoltage", value: ((mv as BigDecimal) / 1000).setScale(3, java.math.RoundingMode.HALF_UP), unit: "V")
            if (t.battery?.charging != null) child.sendEvent(name: "batteryCharging", value: (t.battery.charging ? "true" : "false"))
            if (rssi != null) {
                child.sendEvent(name: "rssi", value: rssi, unit: "dBm")
                child.sendEvent(name: "linkQuality", value: linkQualityFor(rssi))
            }
            if (t.status?.phy != null) child.sendEvent(name: "phy", value: "${t.status.phy}")
            if (delay != null) child.sendEvent(name: "rainDelay", value: delay, unit: "hours")
            child.sendEvent(name: "timerOnline", value: (t.connected ? "online" : "offline"))
        } catch (e) {
            log.warn "b-hyve: could not update a zone of ${deviceId}: ${e.message}"
        }
    }
}

// Brings zone state back in line with the cloud. Short manual runs have been observed
// finishing with no completion frame at all, and nothing is delivered while the socket
// is down, so the websocket alone leaves zones reading open that are not.
// status.watering_status carries current_station and stations; a disagreement here is
// evidence the socket dropped something, so it is logged rather than quietly repaired.
private void reconcileIdle(String deviceId, Map t) {
    def status = t.status
    if (status == null) return
    def ws = status.watering_status
    Integer active = null
    if (ws instanceof Map) {
        active = asInt(ws.current_station)
        if (active == null && ws.stations instanceof List) {
            def first = ws.stations.find { asInt(it?.station) != null }
            if (first != null) active = asInt(first.station)
        }
    }
    if (active != null) {
        def child = getChildDevice(childDni(deviceId, active))
        if (child && child.currentValue("valve") != "open") {
            log.warn "b-hyve: cloud reports station ${active} watering but Hubitat had it closed, correcting (a websocket event was missed)"
            zonesOffFor(deviceId)
            setZone(deviceId, active, "open", null)
        }
        return
    }
    if (anyZoneOpen(deviceId)) {
        log.warn "b-hyve: cloud reports this timer idle but Hubitat had a zone open, correcting (a completion event was missed)"
        zonesOffFor(deviceId)
    }
}

private Boolean anyZoneOpen(String deviceId) {
    Boolean open = false
    eachZoneOf(deviceId) { c -> if (c.currentValue("valve") == "open") open = true }
    return open
}

// The raw account payload contains the street address, rooftop coordinates, MAC
// addresses and the account id. People paste diagnostics into forum threads, so those
// fields are stripped before anything reaches the log.
void dumpDeviceJson() {
    List devices = apiGetDevices()
    List safe = []
    devices.each { d ->
        try {
            Map copy = [:]
            d.each { k, v -> if (!(k in ["address", "full_location", "location", "mac_address", "reference", "user_id", "network_topology_id", "weather_station_id", "weather_forecast_location_id", "smart_watering_device_group_id"])) copy[k] = v }
            if (copy.zones instanceof List) {
                copy.zones = copy.zones.collect { z ->
                    Map zc = [:]
                    z.each { k, v -> if (!(k in ["image_url", "geometry"])) zc[k] = v }
                    return zc
                }
            }
            safe << copy
        } catch (e) {
            log.warn "b-hyve: could not redact a device record, omitting it: ${e.message}"
        }
    }
    log.info "b-hyve devices (address, coordinates, MACs and account id removed): ${JsonOutput.toJson(safe)}"
}

// --- children ---

private String childDni(String deviceId, def station) { "bhyve-${deviceId}-${station}" }

void createZoneDevices() {
    if (!state.timers) refresh()
    state.timers?.each { deviceId, t ->
        (t.zones ?: []).each { z ->
            String dni = childDni(deviceId, z.station)
            if (getChildDevice(dni)) return
            String label = "${t.name} - ${z.name ?: ('Zone ' + z.station)}"
            def child = addChildDevice("gordonthelander", "B-hyve Zone", dni,
                [name: "B-hyve Zone", label: label, isComponent: false])
            child.updateDataValue("deviceId", deviceId)
            child.updateDataValue("station", "${z.station}")
            child.updateDataValue("timerName", "${t.name}")
            log.info "created ${label}"
        }
    }
    refresh()
}

void removeZoneDevices() {
    getChildDevices().each { deleteChildDevice(it.deviceNetworkId) }
    log.info "removed all B-hyve zone devices"
}

// --- websocket ---

void wsConnect() {
    if (!state.token && !login()) return
    try {
        // Orbit never answers our app-level {"event":"ping"}, so that ping proves only
        // that the send did not throw. The platform's own RFC 6455 ping would close a
        // dead socket for us, but it is unproven against Orbit, so it stays opt in.
        Integer ping = asInt(pingSeconds) ?: 0
        interfaces.webSocket.connect(wsHost(),
            headers: ["Origin": apiHost(), "User-Agent": userAgent()],
            pingInterval: ping)
    } catch (e) {
        log.error "b-hyve websocket connect failed: ${e.message}"
        scheduleReconnect()
    }
}

void webSocketStatus(String status) {
    if (logEnable) log.debug "websocket ${status}"
    if (status.startsWith("status: open")) {
        sendEvent(name: "connection", value: "connected")
        state.backoff = 0
        atomicState.intentionalClose = false
        // Orbit returns nothing in reply to app_connection and sends nothing at all
        // on an idle account, so transport open is the only readiness signal there is.
        interfaces.webSocket.sendMessage(JsonOutput.toJson([event: "app_connection", orbit_session_token: state.token]))
        sendEvent(name: "socketOpenedAt", value: new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone))
        runIn(25, "wsPing")
        runIn(3, "flushPending")
        // Reconcile after every reconnect: anything that happened while the socket was
        // down was never delivered, so REST is the only way to find out about it.
        runIn(6, "refresh")
    } else if (status.startsWith("status: closing")) {
        sendEvent(name: "connection", value: "closed")
        if (atomicState.intentionalClose) {
            atomicState.intentionalClose = false
        } else {
            // Orbit closed on us: recover now instead of waiting for the watchdog.
            scheduleReconnect()
        }
    } else {
        sendEvent(name: "connection", value: "disconnected")
        scheduleReconnect()
    }
}

void wsPing() {
    try {
        interfaces.webSocket.sendMessage(JsonOutput.toJson([event: "ping"]))
        runIn(25, "wsPing")
    } catch (e) {
        log.warn "b-hyve ping failed: ${e.message}"
        scheduleReconnect()
    }
}

private void scheduleReconnect() {
    unschedule("wsPing")
    unschedule("wsReconnect")
    Integer n = (state.backoff ?: 0) as Integer
    List delays = [5, 10, 30, 60, 300]
    Integer wait = delays[Math.min(n, delays.size() - 1)]
    state.backoff = n + 1
    log.warn "b-hyve websocket down, reconnecting in ${wait}s"
    runIn(wait, "wsReconnect")
}

void wsReconnect() {
    closeSocket()
    // Re-authenticate rather than reuse a token the cloud may have expired.
    state.token = null
    if (login()) wsConnect()
    else scheduleReconnect()
}

void watchdog() {
    // Measured against a live account: Orbit sends nothing on an idle system and
    // does not answer our ping, so a silent socket is normal. Event silence is NOT
    // evidence of a dead socket, and treating it as such reconnected every cycle.
    // Transport state and a failed send are the only real liveness signals.
    String conn = device.currentValue("connection")
    if (conn != "connected") {
        log.warn "b-hyve websocket is ${conn ?: 'unknown'}, reconnecting"
        wsReconnect()
    }
    refresh()
}

// --- inbound events ---

void parse(String message) {
    // Any frame at all, heartbeat included: transport liveness.
    state.lastFrameAt = now()
    Map json
    try {
        json = new JsonSlurper().parseText(message) as Map
    } catch (e) {
        log.warn "unparseable b-hyve message: ${message.take(200)}"
        return
    }
    String event = json.event
    if (event == "pong") return
    // A real device event. These may legitimately be days apart on an idle timer,
    // so nothing may use this timestamp to decide the connection is broken.
    state.lastDeviceEventAt = now()
    if (logEnable) log.debug "event ${event}: ${message.take(400)}"
    sendEvent(name: "lastEventType", value: event)
    sendEvent(name: "lastEventAt", value: new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone))

    switch (event) {
        case "watering_in_progress_notification":
            setZoneExclusive(json.device_id, json.current_station, json.run_time)
            break
        case "device_idle":
        case "watering_complete":
            zonesOffFor(json.device_id)
            break
        case "change_mode":
            if (json.stations) {
                def first = json.stations.find { asInt(it?.station) != null }
                if (first != null) setZoneExclusive(json.device_id, first.station, first.run_time)
            } else {
                zonesOffFor(json.device_id)
            }
            break
        case "rain_delay":
            eachZoneOf(json.device_id) { it.sendEvent(name: "rainDelay", value: (json.delay ?: 0), unit: "hours") }
            break
        case "battery_status":
            // This frame carries mv and charging only. It has no percent field, so the
            // percentage comes from the REST pass; voltage is the earlier warning anyway.
            eachZoneOf(json.device_id) { c ->
                if (json.mv != null) c.sendEvent(name: "batteryVoltage", value: ((json.mv as BigDecimal) / 1000).setScale(3, java.math.RoundingMode.HALF_UP), unit: "V")
                if (json.charging != null) c.sendEvent(name: "batteryCharging", value: (json.charging ? "true" : "false"))
            }
            break
        case "low_battery":
            log.warn "b-hyve reports a low battery on a timer"
            eachZoneOf(json.device_id) { it.sendEvent(name: "batteryAlarm", value: "low") }
            break
        case "clear_low_battery":
            eachZoneOf(json.device_id) { it.sendEvent(name: "batteryAlarm", value: "ok") }
            break
        case "fault":
            log.warn "b-hyve reported a fault: ${message.take(300)}"
            break
        case "device_connected":
            eachZoneOf(json.device_id) { it.sendEvent(name: "timerOnline", value: "online") }
            break
        case "device_disconnected":
            eachZoneOf(json.device_id) { it.sendEvent(name: "timerOnline", value: "offline") }
            break
        default:
            break
    }
}

private void eachZoneOf(String deviceId, Closure work) {
    getChildDevices().each { c ->
        if (c.getDataValue("deviceId") == deviceId) work(c)
    }
}

private void zonesOffFor(String deviceId) {
    eachZoneOf(deviceId) { c -> closeZone(c) }
}

private void closeZone(def child) {
    if (child.currentValue("valve") == "closed") return
    child.sendEvent(name: "valve", value: "closed")
    child.sendEvent(name: "switch", value: "off")
    child.sendEvent(name: "runTime", value: 0, unit: "minutes")
}

// Opens the running zone and closes only the others. Closing every zone first and
// reopening the active one fired a closed and an open event on the same device in the
// same millisecond, which false-triggers any rule watching the valve.
private void setZoneExclusive(String deviceId, def station, def runTime) {
    Integer active = asInt(station)
    if (active == null) {
        zonesOffFor(deviceId)
        return
    }
    String keep = childDni(deviceId, active)
    eachZoneOf(deviceId) { c -> if (c.deviceNetworkId != keep) closeZone(c) }
    setZone(deviceId, active, "open", runTime)
}

private void setZone(String deviceId, def station, String valveState, def runTime) {
    def child = getChildDevice(childDni(deviceId, station))
    if (!child) return
    child.sendEvent(name: "valve", value: valveState)
    child.sendEvent(name: "switch", value: (valveState == "open" ? "on" : "off"))
    if (runTime != null) child.sendEvent(name: "runTime", value: runTime, unit: "minutes")
}

// --- commands from children ---

// Zero is a value, not a missing argument: Groovy's ?: would turn runFor(0) into a
// full default run. The cap is this driver's own safety limit, not a vendor limit.
private Integer runMinutesFor(BigDecimal minutes) {
    BigDecimal requested = (minutes != null) ? minutes : ((defaultMinutes ?: 5) as BigDecimal)
    if (requested == null) {
        log.error "b-hyve: no run time given and no default is set"
        return null
    }
    if (requested <= 0) {
        log.error "b-hyve: run time must be greater than zero, got ${requested}"
        return null
    }
    Integer cap = asInt(maxMinutes) ?: 60
    Integer mins = Math.round(requested as Double) as Integer
    if (mins < 1) mins = 1
    if (mins > cap) {
        log.error "b-hyve: refusing a ${mins} minute run, over the ${cap} minute safety cap"
        return null
    }
    if (logEnable && requested != (mins as BigDecimal)) {
        log.debug "b-hyve: rounded ${requested} minutes to ${mins}"
    }
    return mins
}

private String orbitTimestamp() {
    def utc = TimeZone.getTimeZone("UTC")
    return new Date().format("yyyy-MM-dd'T'HH:mm:ss'Z'", utc)
}

void zoneOpen(String dni, BigDecimal minutes) {
    def child = getChildDevice(dni)
    if (!child) return
    String deviceId = child.getDataValue("deviceId")
    Integer station = child.getDataValue("station") as Integer
    Integer mins = runMinutesFor(minutes)
    if (mins == null) return
    Map payload = [
        event: "change_mode", mode: "manual", device_id: deviceId,
        timestamp: orbitTimestamp(),
        stations: [[station: station, run_time: mins]]
    ]
    sendWs(payload)
}

void zoneClose(String dni) {
    def child = getChildDevice(dni)
    if (!child) return
    Map payload = [
        event: "change_mode", mode: "manual", device_id: child.getDataValue("deviceId"),
        timestamp: orbitTimestamp(), stations: []
    ]
    sendWs(payload)
}

// A watering command that arrives late is wrong, not merely slow, so a queued
// command expires rather than waiting for the socket indefinitely.
private Integer queueTtlMs() { 90000 }

private void sendWs(Map payload) {
    if (device.currentValue("connection") != "connected") {
        wsReconnect()
        queueCommand(payload)
        return
    }
    if (!rawSend(payload)) {
        // Either the socket took it or it did not, and we cannot tell which, so a
        // watering command whose delivery is uncertain is never replayed.
        log.error "b-hyve command may not have been delivered and was not retried"
    }
}

private Boolean rawSend(Map payload) {
    try {
        if (logEnable) log.debug "sending ${JsonOutput.toJson(payload)}"
        interfaces.webSocket.sendMessage(JsonOutput.toJson(payload))
        return true
    } catch (e) {
        log.error "b-hyve send failed: ${e.message}"
        return false
    }
}

private void queueCommand(Map payload) {
    // One command per timer: the hardware runs a single station at a time, so a
    // newer request supersedes an older one and a stop supersedes a pending start.
    List q = ((state.pending ?: []) as List).findAll {
        it.deviceId != payload.device_id && (now() - ((it.at ?: 0L) as Long)) < queueTtlMs()
    }
    if (q.size() >= 8) {
        log.error "b-hyve command queue is full, dropping this command"
        return
    }
    q << [deviceId: payload.device_id, at: now(), payload: payload]
    state.pending = q
    sendEvent(name: "pendingCommands", value: q.size())
    log.warn "b-hyve websocket down, command queued for up to ${(queueTtlMs() / 1000) as Integer}s"
}

void flushPending() {
    List q = (state.pending ?: []) as List
    clearPending()
    q.each { entry ->
        if ((now() - ((entry.at ?: 0L) as Long)) > queueTtlMs()) {
            log.warn "b-hyve queued command expired and was NOT sent"
            return
        }
        rawSend(entry.payload as Map)
    }
}

private void clearPending() {
    state.pending = []
    sendEvent(name: "pendingCommands", value: 0)
}
