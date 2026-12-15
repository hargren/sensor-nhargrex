# sensor-esp32

Rust firmware (ESP-IDF, `std`) for the basement sensor: an ESP32-S3 DevKitC-1 (N16R8) with a BME280
(temperature, humidity, pressure). Every 60 s it publishes a reading to the Mosquitto broker on the
Raspberry Pi, where `sensor-bridge` passes it to Firestore as the `basement-climate` device. Water
flow (hall-effect sensor) comes later.

## MQTT

All retained. `basement` is the board's name, cfg.toml's `device`.

| Topic | Payload |
|---|---|
| `home/basement/status` | `online`, or `offline` (the broker's last will when the board disappears) |
| `home/basement/info` | `{"mac":"98:c3:77:..","ip":"192.168.1.246","firmware":"0.2.0","chip":"esp32s3","reset":"PowerOn"}`, on every connection |
| `home/basement/climate/state` | `{"temp_c":19.42,"temp_f":66.96,"humidity":45.1,"pressure_hpa":1012.3,"rssi":-58,"uptime_s":1234,"ts":1797000000}` |
| `home/basement/climate/status` | `ok`, or `error: <reason>` (e.g. `error: BME280 not found (check the wiring: ...)`) |

`ts` is the reading's time (Unix seconds), sent once the clock has been set over the internet
(SNTP). `reset` says why the board last started: `Brownout` means the power supply sagged.

The broker (Pi, port 1883) needs a user name and password; the `basement` account may only publish
under `home/basement/`. Watch it from the Pi:

```
. ~/.config/mqtt/bridge.env; mosquitto_sub -h localhost -u "$MQTT_USER" -P "$MQTT_PASS" -t 'home/#' -v
```

## Wiring

| BME280 | ESP32-S3 |
|---|---|
| VCC (or VIN) | 3V3 |
| GND | GND |
| SDA | GPIO4 |
| SCL | GPIO5 |

Keep the BME280 a few cm from the board on its wires: the ESP32's warmth reads 1-3 °C high otherwise.
On the N16R8 avoid GPIO35-37 (used by the PSRAM) and the strapping pins 0, 3, 45, 46.

## Settings

`cfg.toml` (git-ignored; copy `cfg.toml.example`) holds the Wi-Fi networks (2.4 GHz only) and the
MQTT password (on the Pi in `~/.config/mqtt/basement.env`). `build.rs` compiles them in, so rebuild
and reflash after changing them. With more than one network (`wifi = [...]`), the board scans each
time it connects and joins the strongest one in range, so it can move between places.

`mqtt_url` can name the hub instead of giving its address, e.g. `mqtt://az-hub.local:1883`: the
board looks the name up by mDNS (the hub runs avahi), so it works on whatever network the hub is
on. It remembers the address it found (in NVS) and uses it if a lookup fails, e.g. while the hub is
still starting after a power cut; while the broker can't be reached it looks the name up again
every 2 minutes, in case the hub got a new address.

## Build and flash (Windows, PowerShell)

One-time tools: `rustup` (winget `Rustlang.Rustup`), `cargo install espup espflash ldproxy`,
`espup install --targets esp32s3 --std`, and Windows long paths enabled.

```
. $env:USERPROFILE\export-esp.ps1
cd C:\src\sensor-nhargrex\sensor-esp32
cargo build            # first build ~30 min (downloads ESP-IDF to ~/.espressif); then ~1 min
```

Flash over USB (the port marked UART) with `ota/usb-flash.sh COM11` from Git Bash, then
`espflash monitor --port COM11` for the log. It writes the two-slot flash layout and the bootloader
that over-the-air updates need. After that, update boards through their hub: see
[ota/README.md](ota/README.md). (`cargo run` still flashes and shows the log, but with espflash's
default single-slot layout, which turns over-the-air updates off until `usb-flash.sh` is run.)

Build output goes to `C:\t\esp32` (set in `.cargo/config.toml`), not `target\`: ESP-IDF breaks on
long Windows paths. The log shows the board's Wi-Fi MAC, its IP and every reading; it is named
`sensor-<device>` on the network (e.g. `sensor-basement`).

## Behaviour

- Readings are logged over USB even without Wi-Fi, so the sensor can be checked on its own.
- It checks the chip really is a BME280 (a BMP280 has no humidity; the log and status say so).
- Without a working sensor the board keeps running: after 3 failed reads in a row the climate
  status says `error: ...`, and it keeps looking for the sensor every reading; `ok` again once it
  reads. After 30 failed reads in a row (about 30 minutes) of a sensor that had been working, it
  restarts, in case the I2C bus is stuck.
- The sensor runs at 1x oversampling with no filter, so a measurement takes under 10 ms. The
  driver's default (16x pressure) takes 40-46 ms but the driver reads after 40 ms, which returned
  the chip's power-on values and could leave it frozen on them (21.70 °C, 74.7 %, 696.9 hPa).
- The first measurement after the sensor is set up is thrown away. Readings outside the BME280's
  range count as failed reads, and so do readings exactly the same three times in a row (frozen;
  the sensor is set up again).
- Wi-Fi and MQTT reconnect by themselves; the board restarts if Wi-Fi stays down 10 minutes.
- Power it from a plain 5 V USB charger or the PC. A USB-C socket on other equipment (an LED light)
  can carry 12-24 V and burnt out the first board.
