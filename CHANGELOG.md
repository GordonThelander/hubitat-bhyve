# Changelog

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
