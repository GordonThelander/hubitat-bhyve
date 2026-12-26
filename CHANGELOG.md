# Changelog

## 1.0.4 - 2026-12-26

- New connector attribute `timerNames`: each timer's name as the B-hyve account has it, as JSON
  `{timer id: name}`, refreshed every 15 minutes and sent only when a name changes. A timer renamed
  in the B-hyve app was previously seen only in the driver's internal state. Zone labels are not
  touched, so names set on the hub are kept.

## 1.0.3 - 2026-12-13

- Starting a zone no longer fires a spurious `closed` event on that same zone. The handler
  closed every zone on the timer and then reopened the active one, so the running zone emitted
  `closed` and `open` within the same millisecond. Measured on a live timer: three valve events
  in 52 ms on a single zone start, two of them wrong. Any Rule Machine rule watching for a
  valve closing would have false-triggered on every start. Only the other zones are closed now.
- A zone already reading closed is not sent a redundant close.

## 1.0.2 - 2026-12-13

Early warning, and the state gaps the websocket alone cannot close. No change to device
network IDs.

- New zone attributes: `batteryVoltage`, `batteryCharging`, `batteryAlarm`, `linkQuality` and
  `phy`. Battery voltage falls before the coarse percentage moves, and link quality names the
  Bluetooth hop between timer and hub, which is the usual cause of a slow or lost command.
- `battery_status` frames are read correctly. The handler previously read a `percent` field
  that frames do not contain, so the event produced nothing. Voltage and charging come from
  the frame; the percentage comes from the REST pass, as before.
- `low_battery`, `clear_low_battery` and `fault` events are handled instead of ignored.
- Reconciliation now corrects state in both directions. Short manual runs have been observed
  finishing with no completion frame, which left a zone reading open until the next pass, and
  nothing is delivered at all while the connection is down. Both `watering_status.stations`
  and `watering_status.current_station` are read, and every correction is logged as a warning,
  because it means an event was missed.
- State is re-read after every reconnect rather than waiting for the next scheduled pass.
- `socketOpenedAt` is exposed, so a rule can judge the integration itself.
- The diagnostic dump is redacted. It previously wrote the account's street address, rooftop
  coordinates, MAC addresses and account id into the hub log, which is a poor thing to have in
  a file people paste into forum threads.
- Hubitat's own websocket ping interval is now a preference, default off. Orbit does not answer
  the application level ping, so it proves only that the send succeeded.

## 1.0.1 - 2026-12-13

Reliability fixes. No change to device network IDs, so existing zone devices and the
automations referencing them are unaffected.

- The watchdog no longer treats websocket silence as a dead connection. Orbit sends nothing at
  all on an idle account and does not answer the keepalive ping, so the previous check fired on
  every quiet cycle and tore down and rebuilt a healthy connection roughly every fifteen
  minutes. Reconnects are now driven by transport state and failed sends.
- A failed login at startup now still schedules the watchdog and a retry. Previously nothing
  was scheduled, so a driver that could not reach Orbit when it started stayed dead until
  Initialize was pressed by hand.
- An unexpected close now schedules a reconnect instead of waiting for the next watchdog pass.
  An intentional close no longer triggers a reconnect, and reconnect jobs cannot stack.
- Commands issued while the connection is down are held in a short queue instead of a single
  retry slot that later commands overwrote. A queued command expires after 90 seconds rather
  than watering late, a newer command for a timer supersedes an older one, and a command whose
  delivery is uncertain is never replayed.
- `runFor(0)` is refused. It previously ran for the default time, because Groovy's `?:` treats
  zero as a missing value. Runs are also capped by a new Safety cap preference, 60 minutes by
  default.
- A transient HTTP failure no longer discards the session token. Only a 401 or 403 forces a
  new login.
- Device records are read individually, so one unreadable record no longer stops the rest of
  the account being discovered, and numeric fields convert null-safely.
- The fifteen minute reconciliation pass now clears a zone left reading open after a hub
  restart or a missed event, once the cloud reports that timer idle. It never infers that a
  zone is running.
- Documentation corrected: the README and release post claimed nothing polls, while the
  watchdog has always called refresh every fifteen minutes.

## 1.0.0 - 2026-12-13

First release.
