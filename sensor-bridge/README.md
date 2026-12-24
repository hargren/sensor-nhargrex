# sensor-bridge

Runs on the Raspberry Pi. It takes the readings the ESP32 sensor boards send to the Pi's
Mosquitto broker (every 60 s) and keeps Firestore up to date, writing as little as possible so the
project stays inside Firestore's free allowance. It also sends temperature alerts to the phone (FCM).

## MQTT topics

One board per room, one or more sensors per board. The board's MQTT account may only publish under
`home/<board>/`. Today: the basement ESP32 (`basement-climate`), and the door service on this Pi
acting as the `garage` board (`garage-climate` from its DHT22, `garage-door` with
`{"open": 0|1}`).

| Topic | Payload | Retained |
|---|---|---|
| `home/<board>/status` | `online`, or `offline` (the broker's last will for the board) | yes |
| `home/<board>/info` | `{"mac": "...", "ip": "...", "firmware": "...", "chip": "..."}` | yes |
| `home/<board>/<type>/state` | `{"temp_c": 18.9, "temp_f": 66.0, "humidity": 41.0, "pressure_hpa": 949.9, "rssi": -48, "uptime_s": 65}` | yes |
| `home/<board>/<type>/status` | `ok`, or `error: <reason>` | yes |

Board and type names are lowercase letters, digits and hyphens. A state message's numbers become
the device's readings, except `rssi`, `uptime_s` and `ts` (the reading's time in Unix seconds, once
the firmware has a clock).

## Firestore

Everything is under `sensors/<uid>/`, where `<uid>` is the owner's Firebase uid.

| Document | Holds | Written |
|---|---|---|
| `devices/<board>-<type>` (e.g. `basement-climate`) | `name`, `icon`, `location`, `type`, `board`, `hub`, `online`, `status` (`ok` / `sensor_error` / `board_offline` / `stale`), `status_detail`, `status_since`, `readings`, `reading_time`, `changed` (when an event reading such as a door's `open` last changed; null if unknown), `trend` (e.g. `{"pressure_hpa": -1.8, "temp_f": 0.4}`: the change over the last 3 hours; empty for the first 3 hours), `range` (e.g. `{"temp_f": {"min": 58.1, "max": 67.9}}`: each measurement's lowest and highest over the last 24 hours), `range_since` (when the hours `range` covers start), `alert` (for a sensor with `temp_f`: `{"state": "normal" / "high" / "low", "since", "low_f", "high_f", "custom"}`, the thresholds in force and whether the app set them; null otherwise), `rssi`, `updated` | when its status changes, when the app asks for a refresh, when an event reading changes (a door's `open`), when its alert state changes, and when the app changes its thresholds |
| `alerts/<device id>` | `low_f`, `high_f`: the device's own alert thresholds | by the app; the bridge only reads them |
| `devices/<id>/hourly/<yyyyMMddHH>` (UTC hour) | `start`, `samples`, `stats: {reading: {min, avg, max}}` | once, when the hour is over |
| `hubs/<hub>` (e.g. `pi`) | `name`, `started`, `state` (`running` / `stopping`), `last_seen`, `answered`, `services`, `stats`, `network: {ssid, ip}`, `last_outage`, `boards: {<board>: {online, since, info, last_seen}}`, `locations: {<location>: {name, icon}}` | at start and stop, on a refresh, when a board goes on/offline or its info changes, after an outage |

For a door, the hourly average of `open` is the fraction of the hour it was open. A sensor is
`stale` when no reading has arrived for 10 minutes while its board is online. The
bridge writes only the fields it owns, so fields the app may add later (such as `settings`) are kept.
The trend compares the average of the last 15 minutes with the average of the same 15 minutes 3
hours earlier (for `pressure_hpa` and `temp_f`); the readings it needs are kept in the state file,
so a restart doesn't reset it. The app turns the pressure's into a rising/falling arrow.
The range comes from the hourly min/max of the last 24 hours plus the hour in progress (so it covers
24 to 25 hours); those are kept in the state file too. While the bridge has less than a day of them,
`range_since` says how far back it goes.
Friendly names and icons for devices and locations come from the config file
(`[devices.<id>]`, `[locations.<id>]`; see `config.example.toml`).

About 30-40 writes a day per device: 24 hourly summaries plus refreshes and status changes. (The
free allowance is 20,000 writes a day.)

**Refresh.** When the app opens it writes `sensorsRefreshRequest/<uid>` (`r_ts`, `r_cmd: 1`), which
the door service already answers. The bridge answers too: it writes the latest reading and status
to every device document and sets `hubs/<hub>.answered` to the request's `r_ts`, so the app can tell
the bridge (and so the Pi) is alive. Requests more than 15 s old are ignored.

**Reboot.** The app's "Reboot the hub" writes `r_cmd: 3` (only the owner may). Where a door service
runs (the Pi 4) it reboots the Pi and the bridge ignores the request; on a hub without one (az-hub)
set `reboot = true` in the config and the bridge reboots it (`sudo -n /usr/sbin/reboot`, so the
hub's user needs passwordless sudo). It notes the request in its state file before rebooting, so a
request is acted on once only, even if the phone's clock is ahead.

**Shut down.** The app's "Shut down the hub" writes `r_cmd: 4` (only the owner may), and the bridge
powers the hub off (`sudo -n /usr/sbin/poweroff`) on every hub unless its config says
`shutdown = false`; it's noted in the state file the same way. A Pi has no power button: it stays off
until its power is unplugged and plugged back in, then boots as usual.

**Alerts.** A sensor's `temp_f` is checked against its thresholds at every live reading: the
config's `[alerts]` (`low_f = 32`, `high_f = 110` unless set), or the device's own from the app
(`alerts/<device id>`, picked up within seconds and checked against the latest reading at once, so
the alert state shown always fits the thresholds). Going above the high or below the low sends a
notification ("Garage too hot: 111°F") to the token in `fcmTokens/<uid>`; coming back sends "back
to normal", once the reading is 3 °F back inside (so a reading hovering at the threshold doesn't
send alert after alert). At most one "too hot" (or "too cold") per sensor per hour; one held back
that way gets no "back to normal" either. No alert at startup: the first reading only notes where
the temperature is, and the state is saved across restarts, so a reading that's still too hot after
the daily reboot doesn't alert again (one that crossed while the Pi was down does). An alert goes to
the owner and to everyone they've shared their sensors with who wants the alerts (below), and one
that can't be sent is retried for an hour.

**Sharing.** The owner shares their sensors from the app's Sharing screen, by the other person's
Google email: `sensorsAccess/<uid>` (outside `sensors/`) holds `name` (what those people see),
`viewers` and `notify` (the viewers who get the alerts; each can turn them off), all emails in
lower case. The Firestore rules (`sensor-cloud/firestore.rules`) let viewers read the owner's
sensors, ask for a refresh (`r_cmd: 1` only) and set alert thresholds; nothing else, and not the
camera's clips. The bridge looks up each `notify` email's uid with Firebase Auth (so a hub with its
own service account needs the Firebase Authentication Viewer role) and sends to its `fcmTokens`.
`share_with` in the config shares the sensors when the bridge starts, but only if they've never been
shared: after that the app is in charge, so someone the owner removed isn't added back.
`share_admins` (some of those emails) also lets them reboot and shut down the hub from the app.

**Restarts.** The hours in progress (and the recent readings for trends and ranges, and the alert
states) are saved in `~/.local/state/sensor-bridge/state.json` every
10 minutes and on stop, so the daily 07:05 reboot doesn't cut an hour short; an hour that ended
while the bridge was stopped is written when it starts again.

**Outages.** Every 30 s the bridge notes what the hub's Wi-Fi is doing (from NetworkManager) and
whether its Firestore writes go through. When the hub can't reach Firestore for 2 minutes or more,
it says why in `hubs/<hub>.last_outage` once it's back: `start`, `end`, `minutes`, `ssid`, `causes`
(minutes of each: `no_address`, on Wi-Fi but no address from the router; `no_wifi`; `no_internet`,
an address but no internet; `hub_off`, the hub off or the bridge not running) and a `summary`, also
logged. The Wi-Fi device is `wlan0` unless the config says `wifi_device`.

**Firestore listeners.** The refresh and alert-settings listeners are renewed every hour, but only
once a quick read shows Firestore answering: a listener closed while offline leaves a thread behind
that keeps reconnecting and starting threads until the service has none left. If the bridge ever has
more than 100 threads it exits, and systemd starts it again.

## Files

| File | |
|---|---|
| `bridge_core.py` | what to write and when (no I/O, so it can be tested) |
| `sensor_bridge.py` | the service: MQTT, Firestore, the refresh and alert-settings listeners, FCM to the owner and viewers |
| `test_bridge_core.py` | tests, above all of the write rate: `python -m unittest -v` |
| `mock_esp32.sh` | pretends to be a board, for testing without hardware |
| `config.example.toml` | settings; copy to `~/.config/sensor-bridge/config.toml` |
| `sensor-bridge.service` | systemd unit |

## Install on the Pi

A hub of its own (like az-hub: any Pi on Raspberry Pi OS Lite 64-bit, Zero 2 W to Pi 5): run
`hub/install.sh`, see [hub/README.md](hub/README.md). Not on `raspberrypi` (the Pi 4), which also
runs the door service; there, by hand:

```
cd ~/sensor-nhargrex && git pull
python3 -m venv ~/.venvs/sensor-bridge
~/.venvs/sensor-bridge/bin/pip install -r sensor-bridge/requirements.txt
mkdir -p ~/.config/sensor-bridge && cp sensor-bridge/config.example.toml ~/.config/sensor-bridge/config.toml
sudo cp sensor-bridge/sensor-bridge.service /etc/systemd/system/
sudo systemctl enable systemd-time-wait-sync   # so the bridge waits for the clock (no clock battery)
sudo systemctl daemon-reload && sudo systemctl enable --now sensor-bridge
journalctl -u sensor-bridge -f
```

It uses the door service's `/etc/sensor-nhargrex/vars` (`GOOGLE_APPLICATION_CREDENTIALS`,
`GOOGLE_USER_ID`) and the read-only `bridge` MQTT account in `~/.config/mqtt/bridge.env`. Python runs
with `-E` so the `PYTHONPATH` in that vars file (the door service's libraries) doesn't apply.

## Testing without hardware

```
set -a; . /etc/sensor-nhargrex/vars; set +a
./mock_esp32.sh basement 20 &                                   # a fake basement board
~/.venvs/sensor-bridge/bin/python -E sensor_bridge.py --dry-run  # logs the writes instead of making them
```

Stopping the mock publishes `offline`, as the broker would for a real board.
