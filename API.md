# Orbit B-hyve Cloud API

A Hubitat parent/child driver pair that controls Orbit b-hyve irrigation timers through
Orbit's cloud API, with live state over a websocket rather than polling.

## Why the cloud, on purpose

B-hyve battery hose timers (the `HT-` models) are **Bluetooth LE devices**. They do not
join WiFi. A separate mains-powered hub (the `BH-1`) bridges them to Orbit's cloud, and
the phone app reaches a timer by one of two paths: directly over BLE when the phone is
near it, or cloud to hub to timer when it is not.

The direct BLE path is the unreliable one. A common complaint, and the one that prompted
this, is an app that works perfectly from the other side of the country and drops out
standing next to the tap. Driving the cloud API removes that path entirely, so an
integration built this way is more reliable than the vendor app, not less.

Two consequences worth knowing before you build on this:

- **Everything needs internet.** There is no local control. If that is unacceptable,
  this is the wrong product, not the wrong integration.
- **The hub-to-timer link is still BLE and still measurable.** Each timer's status
  carries `rssi` and `phy` (for example `le_1m_1000`). That RSSI is the timer's link to
  the bridge, nothing to do with WiFi. Weak values there explain dropped commands and
  timers that look dead but aren't.

## Contents

| File | Status | Purpose |
| --- | --- | --- |
| `drivers/B_hyve_Connector_Driver.groovy` | Working, tested on a C-8 | Parent. Login, device discovery, the websocket, reconnect/backoff, reconciliation, child creation, and all command sending. |
| `drivers/B_hyve_Zone_Driver.groovy` | Working, tested on a C-8 | Child. One device per station, Valve + Switch + Battery, with a `runFor(minutes)` command. |

This document is the developer reference: what the API does and how it behaves. For
installing and using the package, see [README.md](README.md).

## The API

Not documented by Orbit, and not endorsed by them. Endpoints below were read from the
community `pybhyve` and `bhyve-home-assistant` projects and then confirmed against a live
account. They can change without notice.

### Authenticate

```
POST https://api.orbitbhyve.com/v1/session
Content-Type: application/json

{"session": {"email": "user@example.com", "password": "..."}}
```

The reply carries `orbit_session_token` and `user_id`. Every later REST call sends the
token in an **`Orbit-Session-Token`** header. It is not a bearer token and it is not
`orbit-api-key`, which is the first thing most people get wrong.

Send browser-shaped headers with it:

```
Accept: application/json, text/plain, */*
Referer: https://api.orbitbhyve.com
User-Agent: Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 ...
```

A request made without them once returned `{"message": "not authorized"}` against
credentials that were valid. That observation was not isolated against other causes, so
treat the headers as cheap insurance rather than a proven requirement.

### Discover

```
GET https://api.orbitbhyve.com/v1/devices
Orbit-Session-Token: <token>
```

Returns a list. Two `type` values matter:

- `bridge` — the WiFi hub. Has no zones and nothing to water.
- `sprinkler_timer` — a timer. Carries `num_stations`, a `zones` array of
  `{station, name, sprinkler_type, soil_type, ...}`, `battery` as
  `{percent, mv}`, `is_connected`, and a `status` object holding `run_mode`,
  `rain_delay`, `rssi`, `phy` and `watering_status`.

Station numbers are 1-based and are the identity you command against.

### Live state

```
wss://api.orbitbhyve.com/v1/events
```

First frame after connect:

```json
{"event": "app_connection", "orbit_session_token": "<token>"}
```

Then send `{"event": "ping"}` every 25 seconds. The server does not keep an idle socket
open for you, and a missed ping is the usual cause of a connection that goes quiet
without ever reporting an error.

Inbound events worth handling: `watering_in_progress_notification` (carries
`current_station` and `run_time`), `device_idle`, `change_mode`, `rain_delay`,
`battery_status`, `device_connected` and `device_disconnected`.

### Commands

Commands go **out over the same websocket**, not over REST. Start a station:

```json
{
  "event": "change_mode",
  "mode": "manual",
  "device_id": "<timer id>",
  "timestamp": "2026-12-13T10:55:00Z",
  "stations": [{"station": 1, "run_time": 5}]
}
```

`run_time` is minutes. `timestamp` is UTC in `yyyy-MM-dd'T'HH:mm:ss'Z'`.

Stop by sending the same frame with an **empty** `stations` array. There is no per-station
stop: the command is device level, so stopping any zone stops whatever that timer is
running.

Two hardware behaviours fall out of this and will shape any rule you write on top:

- A timer runs **one station at a time**. Starting station 2 while station 1 is running
  stops station 1.
- Separate timers are independent and run concurrently.

## Hubitat specifics

**The parent must be a driver, not an app.** `interfaces.webSocket` is exposed to drivers
only. Since the whole design hangs off one websocket, the parent that owns it is a virtual
device, and the zones are its children. That is the single constraint that determines the
shape of this integration.

**One session for all zones.** Eight zone devices logging in separately would be eight
sessions and eight sockets. The parent holds one of each and relays.

**Reconnect deliberately.** `webSocketStatus()` reports `status: open`, `status: closing`
and `failure: ...`. On failure this backs off 5, 10, 30, 60 then 300 seconds rather than
retrying tightly, and re-authenticates rather than reusing a token the cloud may have
expired. A tight reconnect loop against a cloud API is how an account gets rate limited.

**Never reconnect on event silence.** An earlier version forced a reconnect when no frame
had arrived for ten minutes. That is wrong, because Orbit sends nothing at all on an idle
account and does not answer the keepalive ping, so the condition was true on every quiet
cycle and a healthy connection was destroyed roughly every fifteen minutes. Transport state
and a failed send are the only honest liveness signals.

**An intentional close needs `atomicState`, not `state`.** `webSocketStatus()` fires
asynchronously and can run before the calling method's `state` writes are committed, so a
plain `state` flag marking a deliberate close reads stale, every close schedules a reconnect,
and the reconnect closes again. That is a reconnect loop, observed on live hardware.

**Don't poll, but do reconcile.** State arrives on the socket. The only REST read after
startup is a reconciliation pass every fifteen minutes, plus one after each reconnect.
It is not a substitute for the socket; it is there because the socket demonstrably loses
things (see below).

**Never close the zone you are opening.** The obvious implementation of "one station at a
time" is to close every zone on the timer then open the active one. On a live timer that
emitted `closed` and `open` on the same device within one millisecond, three valve events in
52 ms, which false-triggers any rule watching for a valve closing. Close the others only.

## Observed behaviour on live hardware

Measured on a BH-1 Gen 2 hub with two HT-34 four-outlet timers on firmware 141. These are the
behaviours that shape the driver, and none of them are documented by Orbit.

**Command latency varies by an order of magnitude.** The same zone on the same timer has
acknowledged a command in 3 seconds at best and 50 seconds at worst, measured from the
websocket send to the `watering_in_progress_notification` coming back. The variable is the
Bluetooth link between timer and hub, which sat at minus 74 to minus 78 dBm throughout. Any
confirmation timeout must tolerate at least 60 seconds; 25 seconds is far too short.

**Completion events are batched and late, not missing.** A manual run frequently produces no
`watering_complete` or `device_idle` when it ends. They arrive later, bundled with the next
time the timer reports in, often alongside the acknowledgement of the next command. On an
idle timer that can be a long wait, which is why a zone can read open long after it stopped,
and why reconciliation is necessary rather than decorative.

**Orbit never answers the application level ping.** Sending `{"event":"ping"}` every 25
seconds produces no `pong` at all. The ping proves only that the send did not throw. Hubitat's
own protocol level ping, via `pingInterval` on `interfaces.webSocket.connect`, is the proper
mechanism but is unproven against Orbit's server.

**`battery_status` has no percentage.** The frame is `{"event":"battery_status","mv":2711,
"charging":false,...}`. There is no `percent` field. Reading one writes a null battery, and
Hubitat stores the null rather than discarding it, so the device reads `null%` until the next
REST pass. The percentage is only available from `/v1/devices`, as `battery.percent`.

**Voltage leads the percentage.** Two timers reading 79 and 51 percent reported 2.874 V and
2.711 V. Voltage is the better early warning on hardware that fails outdoors. A fresh set
read 100 percent at 3.160 V; a set at 47 percent read 2.683 V.

**`phy` differs between timers on the same hub.** Two HT-34s on one BH-1 hub reported
`le_1m_1000` (ordinary 1M PHY) and `le_coded_s8_125` (long-range coded PHY) at the same
moment, at minus 79 and minus 74 dBm.

**The active-run REST shape**, from `/v1/devices` captured while a zone was watering:

```json
"status": {
  "run_mode": "manual",
  "rssi": -74,
  "phy": "le_1m_1000",
  "watering_status": {
    "current_station": 3,
    "stations": [{"station": 3, "run_time": 2.0}],
    "water_event_queue": [{"event_type": "watering_in_progress", "station": 3, "run_time_sec": 120}],
    "started_watering_station_at": "2026-12-13T12:09:50.000Z",
    "current_time_remaining_sec": 120,
    "total_run_time_sec": 120,
    "status": "watering_in_progress"
  },
  "watering_statuses": []
}
```

Idle, the same field is either `null` or a map with no `current_station`, and `run_mode`
returns to `auto`. Both `current_station` and `stations` should be checked; relying on
`current_station` alone risks treating a running timer as idle.
`current_time_remaining_sec` is a live countdown and is not yet used by this driver.

**Diagnostics leak the account holder's home.** The raw `/v1/devices` payload contains the
street address, formatted address, rooftop latitude and longitude, MAC addresses and the
account id. Anything that logs it should strip those first, because people paste diagnostics
into forum threads.

## Installing

1. Add both drivers under **Drivers Code**.
2. Create a virtual device using **B-hyve Connector**.
3. Enter the b-hyve email and password in its preferences and save.
4. Press **createZoneDevices**.

One child appears per station, labelled `<timer> - <zone>`, with a network id of
`bhyve-<timer id>-<station>` so children survive relabelling. Each exposes Valve,
Switch, Battery and `runFor(minutes)`, plus `runTime`, `rssi`, `rainDelay` and
`timerOnline` attributes.

`dumpDeviceJson` logs the discovery payload with the address, coordinates, MAC addresses and
account id removed, which is the fastest way to see what your own account returns if a model
behaves differently, and is safe to share.

## What is not here

- **Programs and schedules.** The vendor's schedule keeps running and is left alone. It
  is also the safety net: if the hub is down, the garden still gets watered. Moving
  scheduling onto Hubitat is a deliberate later step, not a default.
- **Rain delay as a command.** The attribute is read and reported; setting it is not
  implemented here. The payload is known, `{"event": "rain_delay", "device_id": "...",
  "delay": <hours>}` sent over the websocket, taken from Joe Page's Bhyve+, but it has not
  been confirmed against a live account from this driver, and guessing at a write is how you
  break someone's irrigation.
- **Flow sensors.** Not present on the hardware this was built against.

## Credits

Nothing in this document was discovered by me. The read side, the `/v1/session` login, the
token pair, `/v1/devices` and the websocket handshake and event names, comes from
**Seb Ruiz ([sebr](https://github.com/sebr))** via [`pybhyve`](https://github.com/sebr/pybhyve)
and [`bhyve-home-assistant`](https://github.com/sebr/bhyve-home-assistant), which in turn
credits **[@bachya](https://github.com/bachya)** for the groundwork in
[`aioambient`](https://github.com/bachya/aioambient). The write side, the `change_mode`
payload and the rain delay frame, comes from **Joe Page ([jpage4500](https://github.com/jpage4500))**
via [Orbit Bhyve+](https://github.com/jpage4500/hubitat-drivers/tree/master/orbit-bhyve),
built on earlier Hubitat work by **Kurt Sanders** and **Dominick Meglio**.

My own contribution is verification against a live account and the measurements in
"Observed behaviour on live hardware" above.
