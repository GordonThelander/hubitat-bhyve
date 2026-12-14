/**
 *  B-hyve Zone
 *
 *  One watering zone on an Orbit b-hyve timer. Created by the B-hyve Connector,
 *  which owns the cloud session and relays every command and state change.
 *
 *  Version 1.0.2
 *
 *  Copyright 2026 Gordon Thelander. Licensed under the Apache License, Version 2.0:
 *  https://www.apache.org/licenses/LICENSE-2.0 (see LICENSE in the repository).
 */

metadata {
    definition(name: "B-hyve Zone", namespace: "gordonthelander", author: "Gordon Thelander") {
        capability "Valve"
        capability "Switch"
        capability "Battery"
        capability "Refresh"

        attribute "runTime", "number"
        attribute "batteryVoltage", "number"
        attribute "batteryCharging", "string"
        attribute "batteryAlarm", "string"
        attribute "linkQuality", "string"
        attribute "phy", "string"
        attribute "rssi", "number"
        attribute "rainDelay", "number"
        attribute "timerOnline", "string"

        command "runFor", [[name: "minutes", type: "NUMBER", description: "Minutes to water this zone"]]
    }
    preferences {
        input name: "manualMinutes", type: "number", title: "Minutes for on/open", defaultValue: 5
    }
}

void installed() {
    sendEvent(name: "valve", value: "closed")
    sendEvent(name: "switch", value: "off")
}

void open()  { parent.zoneOpen(device.deviceNetworkId, (manualMinutes != null ? (manualMinutes as BigDecimal) : null)) }
void on()    { open() }

void close() { parent.zoneClose(device.deviceNetworkId) }
void off()   { close() }

void runFor(BigDecimal minutes) {
    parent.zoneOpen(device.deviceNetworkId, minutes)
}

void refresh() { parent.refresh() }
