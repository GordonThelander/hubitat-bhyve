# Orbit B-hyve for Hubitat

Control Orbit b-hyve irrigation timers from Hubitat. One device per zone, live state pushed
from Orbit rather than polled.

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
| `rainDelay` | hours of rain delay currently set |
| `timerOnline` | `online` / `offline` |

`rssi`, `battery` and `timerOnline` are the useful ones for automation. A rule on them tells
you a timer is dying before the garden does.

Updates arrive over a websocket, so a run you start from the b-hyve phone app shows in
Hubitat within a second or so. Nothing polls.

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

1. Install through Hubitat Package Manager, or add both drivers manually under
   **Drivers Code**.
2. **Devices** → **Add Device** → **Virtual**, and choose type **B-hyve Connector**.
3. Open it, enter your b-hyve email and password under Preferences, and **Save Preferences**.
4. Press **Create Zone Devices**.

The connection state should read `connected` and Zone Count should match your timers. The
zone devices appear under the connector's **Child devices** tab and in your main device list.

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

**Nothing updates, but it says connected.** The websocket may have gone quiet. Press
**Initialize**. A watchdog also forces a reconnect automatically if no message arrives for
ten minutes.

**Seeing dropped commands or a timer that looks dead.** Check the `rssi` attribute. That is
the Bluetooth link between the timer and the b-hyve hub, not WiFi. Weak values mean moving
the hub closer to the timers.

Use **Dump Device Json** on the connector to log exactly what your account returns. That is
the fastest thing to include if you report a problem with a model not listed above.

## A note on the API

Orbit publish no API for b-hyve. The endpoints used here were worked out by the community
(`pybhyve` and `bhyve-home-assistant` did the original work) and confirmed against a live
account. Orbit can change them without notice.
