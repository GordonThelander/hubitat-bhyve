# Orbit B-hyve for Hubitat

Control Orbit b-hyve irrigation timers from Hubitat. One device per zone, with live state
pushed from Orbit over a websocket and a REST reconciliation every fifteen minutes.

## What you get

A parent **B-hyve Connector** device plus one **B-hyve Zone** child per station, named after
your own zones.

Each zone child exposes:

| | |
| --- | --- |
| **Valve** | `open` / `close` |
| **Switch** | `on` / `off`, mirroring the valve, so plain switch tiles and Rule Machine work without special handling |
| **Battery** | the timer's battery percentage |
| `runFor(minutes)` | run this zone for a specific number of minutes |
| `runTime` | minutes the current run was started for |
| `rssi` | the timer's radio link to the b-hyve hub, in dBm |
| `linkQuality` | `good` / `fair` / `poor`, derived from `rssi` |
| `phy` | the radio mode the timer is using, as the cloud reports it |
| `batteryVoltage` | the timer's battery voltage, which falls before the percentage does |
| `batteryCharging` | `true` / `false` |
| `batteryAlarm` | `low` / `ok`, from the cloud's own low battery alert |
| `rainDelay` | hours of rain delay currently set |
| `timerOnline` | `online` / `offline` |

`linkQuality`, `batteryVoltage` and `timerOnline` are the useful ones for automation. A rule
on them tells you a timer is dying before the garden does.

Signal strength is worth understanding here. `rssi` is the Bluetooth link between the timer
and the b-hyve hub, not WiFi, and a weak link is the usual reason a command takes a long time
or appears not to arrive. On the test setup, commands have been seen acknowledged in 3 seconds
at best and 43 seconds at worst on the same hardware at around minus 78 dBm. If a timer reads
`poor`, move the hub closer before suspecting anything else.

Battery voltage is exposed because the percentage the cloud reports is coarse. Two timers
reading 80 and 51 percent reported 2.883 V and 2.711 V, so the voltage trend gives earlier
warning of a timer about to start misbehaving.

Updates arrive over a websocket, so a run you start from the b-hyve phone app shows in
Hubitat within a second or so. There is no polling loop for state: the only periodic work is
a reconciliation pass every fifteen minutes that refreshes battery, signal and online state
and corrects any zone whose open or closed state disagrees with the cloud. The same pass runs
after every reconnect.

## Requirements

- A b-hyve account with your timers already set up in the b-hyve app.
- A b-hyve WiFi hub (BH-1 or similar). Hose timers are Bluetooth and reach the internet
  only through that hub.
- An internet connection. See below.

## This is a cloud integration, on purpose

B-hyve hose timers are Bluetooth LE devices. They do not join WiFi. The b-hyve hub bridges
them to Orbit's cloud, and the phone app reaches a timer either directly over Bluetooth when
your phone is nearby, or through the cloud when it isn't.

The direct Bluetooth path is the flaky one. If your app behaves perfectly from work and drops
out while you're standing at the tap, that is what you are seeing. This driver only ever uses
the cloud path, which in practice makes it steadier than the app.

The trade-off is plain: **there is no local control, and no internet means no control.** The
hardware allows no alternative.

## Install

1. Install through Hubitat Package Manager (search for **Orbit B-hyve**), or add both
   drivers manually under **Drivers Code**.
2. **Devices** → **Add Device** → **Virtual**, and choose type **B-hyve Connector**.
3. Open it, enter your b-hyve email and password under Preferences, and **Save Preferences**.
4. Press **Create Zone Devices**.

The connection state should read `connected` and Zone Count should match your timers. The
zone devices appear under the connector's **Child devices** tab and in your main device list.

The connector's `timerNames` attribute holds each timer's name as the b-hyve account has it, as JSON
(`{"<timer id>": "Back Garden"}`). A timer renamed in the b-hyve app shows there within 15 minutes;
zone device labels are left as you set them.

## Your b-hyve schedules keep running

This driver does not touch your programs or schedules. That is deliberate. If your hub is
down, or this driver breaks, your garden still gets watered by the timer itself.

Build Hubitat automation on top of it first, and only consider moving scheduling across once
you trust it.

## Known limits

- **Rain delay is read-only.** The value is reported but cannot be set, because the write
  payload is not confirmed and a wrong guess could suspend someone's irrigation.
- **One station at a time per timer.** This is the hardware, not the driver. Starting a
  second zone on the same timer stops the first. Separate timers run independently.
- **Stopping is device level.** Turning off any zone stops whatever that timer is currently
  running.
- **Programs and schedules** are not exposed as Hubitat objects.
- **Flow sensors** are not handled.
- **A run is capped** at the Safety cap preference, 60 minutes by default. The cap is this
  driver's own limit, not a vendor one. `runFor(0)` is refused rather than silently treated as
  a default-length run.
- **A command sent while the connection is down** is queued for up to 90 seconds and then
  dropped, because a watering command that arrives late is wrong rather than merely late. A
  newer command for a timer replaces a queued one, so a stop cancels a pending start.
- **Reconciliation works in both directions.** Short manual runs have been observed finishing
  with no completion frame at all, and nothing is delivered at all while the connection is
  down, so the reconciliation pass corrects a zone reading open that has stopped and a zone
  reading closed that the cloud says is running. Each correction is logged as a warning,
  because it means a websocket event was missed.
- **The platform websocket ping is off by default.** Orbit never answers the application level
  ping, so that ping proves only that the send did not fail. Hubitat's own protocol ping would
  close a dead socket properly, but it has not been proven against Orbit's server, so it is a
  preference you can switch on rather than a default.

## Tested on

Hubitat C-8, platform 2.5.3. BH-1 Gen 2 hub with two HT-34 four-outlet hose timers on
firmware 141.

XR sprinkler controllers and other b-hyve models present the same way in the API and should
work, but have not been tested here. Reports welcome.

## Troubleshooting

**Connection says `login failed`.** Check the email and password by signing in to the b-hyve
app. The driver logs the failure reason.

**Connection says `not configured`.** The email or password preference is empty. Fill both
in and save.

**No zone devices after pressing Create Zone Devices.** Check the logs. Press **Refresh**
first so discovery runs, then try again. Only devices of type `sprinkler_timer` get zones;
the WiFi hub itself has none.

**Nothing updates, but it says connected.** Press **Initialize** to reconnect. Silence on
its own is normal: Orbit sends nothing while nothing is happening, so the driver does not
treat a quiet connection as a dead one. It reconnects by itself when the connection reports
anything other than connected, or when a command fails to send, and the fifteen-minute
reconciliation corrects any zone state missed in the meantime.

**Seeing dropped commands or a timer that looks dead.** Check the `rssi` attribute. That is
the Bluetooth link between the timer and the b-hyve hub, not WiFi. Weak values mean moving
the hub closer to the timers.

**A timer offline with a blank screen.** Replace the batteries before anything else, even if
they are new. A fresh set straight from the packet has been seen leave an HT-34 dark and
offline; a second set brought it back online within seconds, reading 100 percent at 3.16 V.

**What the timer's own buttons do.** Manual watering, stop and rain delay all work at the
timer with the dial and ZONE button, and the driver sees the result. Do not reprogram the
schedule at the timer while it shows the padlock (the app owns the schedule), and do not
turn the dial to OFF and hold it for 5 seconds: that is a factory reset, which erases the
programs and the pairing with the b-hyve hub.

Use **Dump Device Json** on the connector to log exactly what your account returns. That is
the fastest thing to include if you report a problem with a model not listed above.

## Developer reference

[API.md](API.md) documents the cloud API this package talks to: authentication, discovery,
the websocket frames, the command payloads, and the behaviours measured against live
hardware that the driver has to work around, including command latency, late completion
events and the fields that are not where you would expect them.

## Credits

Orbit publish no API for b-hyve. Nothing here was discovered by me. Every endpoint, every
websocket frame and every command payload in this package came from people who reverse
engineered them first and published the result, and all I added was verification against a
live account and the behavioural notes in [API.md](API.md).

- **Seb Ruiz ([sebr](https://github.com/sebr))** wrote [`pybhyve`](https://github.com/sebr/pybhyve)
  and [`bhyve-home-assistant`](https://github.com/sebr/bhyve-home-assistant). These are the
  origin of the read side: the `/v1/session` login, the `orbit_session_token` and
  `orbit_api_key` pair, `/v1/devices`, and the `app_connection` handshake and event frame
  names on the websocket. Without this work there is no integration on any platform.
- **[@bachya](https://github.com/bachya)**, credited by `pybhyve` itself for
  [`aioambient`](https://github.com/bachya/aioambient), which laid the groundwork that
  library was built on.
- **Joe Page ([jpage4500](https://github.com/jpage4500))** maintains
  [Orbit Bhyve+](https://github.com/jpage4500/hubitat-drivers/tree/master/orbit-bhyve),
  the established Hubitat integration. It is the origin of the write side as used here: the
  `change_mode` command payload and the rain delay frame. Its independent agreement with
  `pybhyve` is the only reason I was willing to send a write to live irrigation at all, and
  it also showed that the device level stop is a limit of the hardware rather than a gap in
  either implementation. Reading it further confirmed which `status.watering_status` fields
  to use for reconciliation and that the websocket needs watching rather than trusting.
  If you want scheduling, programme details, flow sensor support or notifications built in,
  use Bhyve+ instead; this package deliberately stays smaller.
- **Kurt Sanders** and **Dominick Meglio**, for the earlier Hubitat b-hyve drivers that
  Bhyve+ was itself built on.

Everything used here was confirmed against a live account before being relied on. Orbit can
change any of it without notice, and none of it is supported or endorsed by them.

## License

Apache License 2.0 - see [LICENSE](LICENSE).

## Support

Questions and reports go in the release thread on the Hubitat Community:
https://community.hubitat.com/t/release-orbit-b-hyve/168100
