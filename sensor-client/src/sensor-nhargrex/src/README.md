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
sudo rm -f /tmp/sensor-nhargrex.log && cargo build && cargo run

tail -f /tmp/sensor-nhargrex.log
```
## Install
```
sudo systemctl stop sensor-nhargrex && \
sudo rm -f /tmp/sensor-nhargrex.log && \
cargo build --release && \
sudo systemctl daemon-reload && \
sudo systemctl start sensor-nhargrex && \
sudo systemctl status sensor-nhargrex
```
## MQTT
Besides Firestore, the service publishes the garage sensors to the Pi's Mosquitto broker, the same
way the ESP32 boards do, so `sensor-bridge` keeps `sensors/<uid>/devices/garage-climate` and
`garage-door` up to date (see `sensor-bridge/README.md`). All retained:
```
home/garage/status          online, or offline (the broker's last will if the service dies)
home/garage/info            {"service":"sensor-nhargrex","version":"0.1.0"}
home/garage/climate/state   {"temp_f":66.02,"temp_c":18.9,"humidity":40.8}   every minute (DHT22 on GPIO 27)
home/garage/climate/status  ok, or error: DHT22 not responding (after 10 failed reads in a row)
home/garage/door/state      {"open":1} or {"open":0}   on every change and every minute
```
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
## GCloud Untilites
```
gcloud init
gsutil ls gs://<projectId>.appspot.com/videos/<userId> 
gsutil cp gs://<projectId>.appspot.com/videos/<userId>/security-20251130-175019.mp4
```