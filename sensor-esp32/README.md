# sensor-esp32

Rust firmware (ESP-IDF, `std`) for the basement sensor: an ESP32-S3 DevKitC-1 (N16R8) with a BME280
(temperature, humidity, pressure). Every 60 s it publishes a reading to the Mosquitto broker on the
Raspberry Pi. Water flow (hall-effect sensor) comes later.

## MQTT

| Topic | Payload | Retained |
|---|---|---|
| `home/basement/state` | `{"temp_c":19.42,"temp_f":66.96,"humidity":45.1,"pressure_hpa":1012.3,"rssi":-58,"uptime_s":1234}` | yes |
| `home/basement/status` | `online`, or `offline` (the broker's last will when the board disappears) | yes |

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

`cfg.toml` (git-ignored; copy `cfg.toml.example`) holds the Wi-Fi network (2.4 GHz only) and the
MQTT password (on the Pi in `~/.config/mqtt/basement.env`). `build.rs` compiles them in, so rebuild
and reflash after changing them.

## Build and flash (Windows, PowerShell)

One-time tools: `rustup` (winget `Rustlang.Rustup`), `cargo install espup espflash ldproxy`,
`espup install --targets esp32s3 --std`, and Windows long paths enabled.

```
. $env:USERPROFILE\export-esp.ps1
cd C:\src\sensor-nhargrex\sensor-esp32
cargo build            # first build ~30 min (downloads ESP-IDF to ~/.espressif); then ~1 min
cargo run              # flashes over USB (use the port marked UART) and shows the log
```

Build output goes to `C:\t\esp32` (set in `.cargo/config.toml`), not `target\`: ESP-IDF breaks on
long Windows paths. The log shows the board's Wi-Fi MAC, its IP and every reading; it is named
`sensor-basement` on the network.

## Behaviour

- Readings are logged over USB even without Wi-Fi, so the sensor can be checked on its own.
- At start it checks the chip really is a BME280 (a BMP280 has no humidity; the log says so).
- Wi-Fi and MQTT reconnect by themselves; the board restarts if Wi-Fi stays down 10 minutes or
  after 10 failed sensor reads in a row.
