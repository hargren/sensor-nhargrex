# sensor-nhargrex

sensor-nhargrex Rust program
(c) 2024 Nicholas Hargreaves

## Requires
```
export GOOGLE_APPLICATION_CREDENTIALS="/opt/.security/<firebase-security.json>"
export GOOGLE_USER_ID="<userId>"
export GOOGLE_PROJECT_ID=<projectId>
export export FIREBASE_STORAGE_BUCKET="<projectId>.appspot.com"
```
## Build
```
cargo build && cargo run    # logs to the terminal
```
## Install
```
sudo systemctl stop sensor-nhargrex && \
cargo build --release && \
sudo cp sensor-nhargrex.service /etc/systemd/system/ && \
sudo systemctl daemon-reload && \
sudo systemctl start sensor-nhargrex && \
sudo systemctl status sensor-nhargrex
```
The log (with the Python module's) is in the journal, kept across the morning reboots:
```
journalctl -u sensor-nhargrex -f
journalctl -u sensor-nhargrex --since yesterday
```
## MQTT
Besides Firestore, the service publishes the garage sensors to the Pi's Mosquitto broker, the same
way the ESP32 boards do, so `sensor-bridge` keeps `sensors/<uid>/devices/garage-climate` and
`garage-door` up to date (see `sensor-bridge/README.md`). All retained:
```
home/garage/status          online, or offline (the broker's last will if the service dies)
home/garage/info            {"service":"sensor-nhargrex","version":"0.1.0"}
home/garage/climate/state   {"temp_c":19.54,"temp_f":67.18,"humidity":39.3,"pressure_hpa":942.0}   every minute (BME280)
home/garage/climate/status  ok, or error: <reason> (after 3 failed reads in a row)
home/garage/door/state      {"open":1} or {"open":0}   on every change and every minute
home/garage/cam/state       {"recording":1} while recording a clip for the app, else 0; every minute
home/garage/cam/status      ok
```
The DHT22s are now only read for the old `sensors/<uid>` document and the notification text; those
go when notifications move to the hub. The low-temperature warning is sensor-bridge's, from the
BME280 (the DHT22 sometimes gives a wild reading).
The MQTT account (`garage`, which may only publish under `home/garage/`) is read from
`~/.config/mqtt/garage.env` (`MQTT_USER=`, `MQTT_PASS=`), or the file named by `MQTT_ENV_FILE`.
Without it the service runs as before, without MQTT.

## To kill
```
ps -eaf | grep sensor | grep nhargrex |  grep -Pio1 'nhargre1\s+\d+' | sed -r s/nhargre1// | xargs kill -9
```
## Hardware
```
GND         --> 5
GPIO PIN 17 --> 6 -- used for door sensor pin
GPIO PIN 27 --> 7 -- used for DHT22 data pin
GPIO PIN 28 --> 8 -- used for DHT22 data pin
```
BME280 on the Pi's I2C bus 1 (enable I2C with `sudo raspi-config nonint do_i2c 0`), on the same
breakout board as the DHT22s, about 15 cm from the Pi:
```
BME280 VCC --> pin 1 (3.3 V)
BME280 GND --> pin 6
BME280 SDA --> pin 3 (GPIO 2)
BME280 SCL --> pin 5 (GPIO 3)
```
CSB and SDO unconnected (address 0x76).
## GCloud Untilites
```
gcloud init
gsutil ls gs://<projectId>.appspot.com/videos/<userId> 
gsutil cp gs://<projectId>.appspot.com/videos/<userId>/security-20251130-175019.mp4
```