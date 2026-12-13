/**
 *  B-hyve Connector
 *
 *  Cloud connector for Orbit b-hyve sprinkler timers. Logs in to the b-hyve cloud,
 *  holds one websocket for live state, and creates a child device per zone.
 *  Zone control and state both ride the websocket, so the flaky local Bluetooth
 *  path the phone app prefers is never used.
 *
 *  Version 1.0.0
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

        command "createZoneDevices"
        command "removeZoneDevices"
        command "dumpDeviceJson"
    }
    preferences {
        input name: "email", type: "text", title: "b-hyve email", required: true
        input name: "password", type: "password", title: "b-hyve password", required: true
        input name: "defaultMinutes", type: "number", title: "Default manual run (minutes)", defaultValue: 5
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
    interfaces.webSocket.close()
    if (!email || !password) {
        log.error "Set the b-hyve email and password first"
        sendEvent(name: "connection", value: "not configured")
        return
    }
    if (login()) {
        refresh()
        wsConnect()
        runEvery15Minutes("watchdog")
    }
}

void uninstalled() {
    interfaces.webSocket.close()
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
        log.error "b-hyve device fetch failed: ${e.message}"
        // A stale token reads as 401; drop it so the next pass logs in again.
        state.token = null
    }
    return out
}

void refresh() {
    List devices = apiGetDevices()
    if (!devices) return
    Map timers = [:]
    devices.each { d ->
        if (d.type == "sprinkler_timer") {
            timers[d.id] = [name: d.name, zones: d.zones ?: [], battery: d.battery, status: d.status,
                            connected: d.is_connected, firmware: d.firmware_version]
        }
    }
    state.timers = timers
    sendEvent(name: "zoneCount", value: timers.values().sum { it.zones.size() } ?: 0)
    timers.each { id, t -> pushTimerState(id, t) }
}

private void pushTimerState(String deviceId, Map t) {
    Integer rssi = t.status?.rssi as Integer
    Integer pct = t.battery?.percent as Integer
    Integer delay = t.status?.rain_delay as Integer
    (t.zones ?: []).each { z ->
        def child = getChildDevice(childDni(deviceId, z.station))
        if (!child) return
        if (pct != null) child.sendEvent(name: "battery", value: pct, unit: "%")
        if (rssi != null) child.sendEvent(name: "rssi", value: rssi, unit: "dBm")
        if (delay != null) child.sendEvent(name: "rainDelay", value: delay, unit: "hours")
        child.sendEvent(name: "timerOnline", value: (t.connected ? "online" : "offline"))
    }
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
        interfaces.webSocket.sendMessage(JsonOutput.toJson([event: "app_connection", orbit_session_token: state.token]))
        runIn(25, "wsPing")
    } else if (status.startsWith("status: closing")) {
        sendEvent(name: "connection", value: "closed")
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
    Integer n = (state.backoff ?: 0) as Integer
    List delays = [5, 10, 30, 60, 300]
    Integer wait = delays[Math.min(n, delays.size() - 1)]
    state.backoff = n + 1
    log.warn "b-hyve websocket down, reconnecting in ${wait}s"
    runIn(wait, "wsReconnect")
}

void wsReconnect() {
    interfaces.webSocket.close()
    // Re-authenticate rather than reuse a token the cloud may have expired.
    state.token = null
    if (login()) wsConnect()
    else scheduleReconnect()
}

void watchdog() {
    Long last = (state.lastMessageAt ?: 0L) as Long
    if (last && (now() - last) > 600000) {
        log.warn "b-hyve websocket silent for 10 minutes, forcing reconnect"
        wsReconnect()
    }
    refresh()
}

// --- inbound events ---

void parse(String message) {
    state.lastMessageAt = now()
    Map json
    try {
        json = new JsonSlurper().parseText(message) as Map
    } catch (e) {
        log.warn "unparseable b-hyve message: ${message.take(200)}"
        return
    }
    String event = json.event
    if (event == "pong") return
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

private String orbitTimestamp() {
    def utc = TimeZone.getTimeZone("UTC")
    return new Date().format("yyyy-MM-dd'T'HH:mm:ss'Z'", utc)
}

void zoneOpen(String dni, BigDecimal minutes) {
    def child = getChildDevice(dni)
    if (!child) return
    String deviceId = child.getDataValue("deviceId")
    Integer station = child.getDataValue("station") as Integer
    BigDecimal mins = minutes ?: (defaultMinutes ?: 5)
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

private void sendWs(Map payload) {
    if (device.currentValue("connection") != "connected") {
        log.warn "b-hyve websocket not connected, reconnecting before command"
        wsReconnect()
        runIn(5, "retrySend", [data: payload])
        return
    }
    if (logEnable) log.debug "sending ${JsonOutput.toJson(payload)}"
    interfaces.webSocket.sendMessage(JsonOutput.toJson(payload))
}

void retrySend(Map payload) {
    if (device.currentValue("connection") == "connected") {
        interfaces.webSocket.sendMessage(JsonOutput.toJson(payload))
    } else {
        log.error "b-hyve command dropped, websocket still down"
    }
}
