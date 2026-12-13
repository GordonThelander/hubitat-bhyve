/**
 *  B-hyve Connector
 *
 *  Cloud connector for Orbit b-hyve sprinkler timers. Logs in to the b-hyve cloud,
 *  holds one websocket for live state, and creates a child device per zone.
 *  Zone control and state both ride the websocket, so the flaky local Bluetooth
 *  path the phone app prefers is never used.
 *
 *  Version 1.0.1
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

        command "createZoneDevices"
        command "removeZoneDevices"
        command "dumpDeviceJson"
    }
    preferences {
        input name: "email", type: "text", title: "b-hyve email", required: true
        input name: "password", type: "password", title: "b-hyve password", required: true
        input name: "defaultMinutes", type: "number", title: "Default manual run (minutes)", defaultValue: 5
        input name: "maxMinutes", type: "number", title: "Safety cap on a single run (minutes)", defaultValue: 60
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
            if (rssi != null) child.sendEvent(name: "rssi", value: rssi, unit: "dBm")
            if (delay != null) child.sendEvent(name: "rainDelay", value: delay, unit: "hours")
            child.sendEvent(name: "timerOnline", value: (t.connected ? "online" : "offline"))
        } catch (e) {
            log.warn "b-hyve: could not update a zone of ${deviceId}: ${e.message}"
        }
    }
}

// Clears a zone left reading open after a hub restart or a missed event. It only
// ever clears state the cloud reports as idle and never infers that a zone IS
// running, because the active shape of /v1/devices has not been confirmed.
private void reconcileIdle(String deviceId, Map t) {
    def status = t.status
    if (status == null) return
    def ws = status.watering_status
    if (ws instanceof Map && asInt(ws.current_station) != null) return
    String mode = status.run_mode
    if (mode == null || mode == "manual") return
    if (anyZoneOpen(deviceId)) {
        log.info "b-hyve: timer reports idle, clearing stale open zone state"
        zonesOffFor(deviceId)
    }
}

private Boolean anyZoneOpen(String deviceId) {
    Boolean open = false
    eachZoneOf(deviceId) { c -> if (c.currentValue("valve") == "open") open = true }
    return open
}

void dumpDeviceJson() {
    List devices = apiGetDevices()
    log.info "b-hyve devices: ${JsonOutput.toJson(devices)}"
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
        interfaces.webSocket.connect(wsHost(),
            headers: ["Origin": apiHost(), "User-Agent": userAgent()],
            pingInterval: 0)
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
        runIn(25, "wsPing")
        runIn(3, "flushPending")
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
            zonesOffFor(json.device_id)
            setZone(json.device_id, json.current_station, "open", json.run_time)
            break
        case "device_idle":
        case "watering_complete":
            zonesOffFor(json.device_id)
            break
        case "change_mode":
            if (json.stations) {
                zonesOffFor(json.device_id)
                json.stations.each { s -> setZone(json.device_id, s.station, "open", s.run_time) }
            } else {
                zonesOffFor(json.device_id)
            }
            break
        case "rain_delay":
            eachZoneOf(json.device_id) { it.sendEvent(name: "rainDelay", value: (json.delay ?: 0), unit: "hours") }
            break
        case "battery_status":
            eachZoneOf(json.device_id) { it.sendEvent(name: "battery", value: json.percent, unit: "%") }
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
    eachZoneOf(deviceId) { c ->
        c.sendEvent(name: "valve", value: "closed")
        c.sendEvent(name: "switch", value: "off")
        c.sendEvent(name: "runTime", value: 0, unit: "minutes")
    }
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
