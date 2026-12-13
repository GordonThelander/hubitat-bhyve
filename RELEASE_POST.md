# [RELEASE] Orbit B-hyve

Control your Orbit b-hyve irrigation timers from Hubitat, with one device per zone and live
state pushed from Orbit over a websocket.

The existing b-hyve package hasn't been touched since March 2021, and the general view on
here is that b-hyve can't be driven at all because Orbit publish no API. That second part
isn't quite right. There's no *documented* API, but there is a real one, and this talks to it.

**What you get**

One parent device plus one child per station. Each zone child has Valve and Switch, so it
works on dashboards and in Rule Machine without any special handling, plus a
`runFor(minutes)` command when you want a specific duration. Battery, signal strength, rain
delay and an online flag are exposed as attributes, which means you can get a Hubitat
notification when a timer's battery drops or it stops answering, instead of finding out when
the garden dies.

State arrives over a websocket, so a manual run started from the phone app shows up in
Hubitat within a second. There's no polling loop for state, just a reconciliation pass every
fifteen minutes that refreshes battery, signal and online state.

**Why it's cloud based, deliberately**

The b-hyve hose timers are Bluetooth, not WiFi. The BH-1 hub bridges them. The phone app
talks to a timer either directly over Bluetooth when you're near it, or through the cloud
when you aren't, and the Bluetooth path is the unreliable one. If your app works fine from
the office and drops out standing at the tap, that's what you're seeing. This driver only
ever uses the cloud path, which in practice makes it steadier than the app.

The flip side is honest: there is no local control, and no internet means no control. If
that's a dealbreaker, this is the wrong hardware rather than the wrong driver.

**Tested on**

BH-1 Gen 2 hub with two HT-34 four-outlet hose timers, hub platform 2.5.3, firmware 141 on
the timers. XR sprinkler controllers and flow sensor models should work, since they present
the same way in the API, but I don't own one and haven't tested it. Reports welcome.

**Deliberately not included**

Your b-hyve schedules are left alone and keep running. That's intentional: if your hub is
down or this driver breaks, your garden still gets watered. Build Hubitat automation on top
of it, and only move scheduling across once you trust it.

Rain delay is reported but can't be set. I haven't confirmed the write payload against a live
account, and guessing at a write that could suspend someone's irrigation isn't worth it.

**Install**

Hubitat Package Manager, search for "B-hyve". You'll be asked for your b-hyve email and
password, then press Create Zone Devices on the parent.

Source: https://github.com/GordonThelander/hubitat-bhyve
