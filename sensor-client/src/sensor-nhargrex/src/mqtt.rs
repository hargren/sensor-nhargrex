//
// Publishes the garage sensors to the Pi's Mosquitto broker the same way the ESP32 boards do, so
// sensor-bridge treats them alike (see sensor-bridge/README.md):
//
//   home/garage/status          "online", or "offline" (the broker's last will if this service dies)
//   home/garage/info            {"service":"sensor-nhargrex","version":"0.1.0"}
//   home/garage/climate/state   {"temp_c":19.9,"temp_f":67.81,"humidity":39.0,"pressure_hpa":941.6}   every minute (BME280)
//   home/garage/climate/status  "ok", or "error: <reason>"
//   home/garage/door/state      {"open":1} or {"open":0}   on every change and every minute
//   home/garage/cam/state       {"recording":1} while recording a clip for the app, else 0; every minute
//   home/garage/cam/status      "ok"
//
// All retained. MQTT is optional: if the credentials can't be read the service runs as before.
//
use rumqttc::{AsyncClient, Event, LastWill, MqttOptions, Packet, QoS};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

const BOARD: &str = "garage";
const CLIENT_ID: &str = "sensor-nhargrex";

#[derive(Clone)]
pub struct Mqtt {
    client: AsyncClient,
    recording: Arc<AtomicBool>, // the camera is recording a clip for the app
}

impl Mqtt {
    /// Connects to the broker in the background; rumqttc reconnects by itself. The MQTT account is
    /// read from $MQTT_ENV_FILE, by default ~/.config/mqtt/garage.env (MQTT_USER=, MQTT_PASS=).
    /// Must be called from within the tokio runtime.
    pub fn start() -> Option<Mqtt> {
        let path = std::env::var("MQTT_ENV_FILE").unwrap_or_else(|_| {
            format!("{}/.config/mqtt/garage.env", std::env::var("HOME").unwrap_or_default())
        });
        let (user, pass) = match read_credentials(&path) {
            Ok(creds) => creds,
            Err(e) => {
                log::warn!("MQTT off: {}: {}", path, e);
                return None;
            }
        };

        let mut options = MqttOptions::new(CLIENT_ID, "localhost", 1883);
        options.set_credentials(user, pass);
        options.set_keep_alive(Duration::from_secs(30));
        options.set_last_will(LastWill::new(topic("status"), "offline", QoS::AtLeastOnce, true));
        let (client, mut eventloop) = AsyncClient::new(options, 32);
        let recording = Arc::new(AtomicBool::new(false));

        let announcer = client.clone();
        let announcer_recording = recording.clone();
        tokio::spawn(async move {
            loop {
                match eventloop.poll().await {
                    Ok(Event::Incoming(Packet::ConnAck(_))) => {
                        // after every (re)connection, replacing the "offline" the broker may have sent
                        log::info!("MQTT connected");
                        let info = format!(
                            r#"{{"service":"sensor-nhargrex","version":"{}"}}"#,
                            env!("CARGO_PKG_VERSION")
                        );
                        publish(&announcer, "info", info);
                        publish(&announcer, "status", "online".to_string());
                        publish(&announcer, "cam/status", "ok".to_string());
                        publish_camera(&announcer, announcer_recording.load(Ordering::SeqCst));
                    }
                    Ok(_) => {}
                    Err(e) => {
                        log::warn!("MQTT: {}; retrying in 10 s", e);
                        tokio::time::sleep(Duration::from_secs(10)).await;
                    }
                }
            }
        });
        Some(Mqtt { client, recording })
    }

    /// The camera started (true) or finished (false) recording a clip for the app.
    pub fn camera(&self, recording: bool) {
        self.recording.store(recording, Ordering::SeqCst);
        publish_camera(&self.client, recording);
    }

    /// Repeats the camera's state, so sensor-bridge doesn't mark it stale between recordings.
    pub fn camera_state(&self) {
        publish_camera(&self.client, self.recording.load(Ordering::SeqCst));
    }

    pub fn climate(&self, temp_c: f32, humidity: f32, pressure_hpa: f32) {
        let temp_f = temp_c * 9.0 / 5.0 + 32.0;
        publish(
            &self.client,
            "climate/state",
            format!(
                r#"{{"temp_c":{:.2},"temp_f":{:.2},"humidity":{:.1},"pressure_hpa":{:.1}}}"#,
                temp_c, temp_f, humidity, pressure_hpa
            ),
        );
    }

    /// ok = false with a reason when the BME280 keeps failing; ok = true once it reads again.
    pub fn climate_status(&self, ok: bool, reason: &str) {
        let status = if ok { "ok".to_string() } else { format!("error: {}", reason) };
        publish(&self.client, "climate/status", status);
    }

    pub fn door(&self, open: bool) {
        publish(&self.client, "door/state", format!(r#"{{"open":{}}}"#, open as u8));
    }
}

fn topic(sub: &str) -> String {
    format!("home/{}/{}", BOARD, sub)
}

fn publish_camera(client: &AsyncClient, recording: bool) {
    publish(client, "cam/state", format!(r#"{{"recording":{}}}"#, recording as u8));
}

/// Queues a retained message; it goes out when connected (the queue holds 32).
fn publish(client: &AsyncClient, sub: &str, payload: String) {
    if let Err(e) = client.try_publish(topic(sub), QoS::AtLeastOnce, true, payload) {
        log::warn!("MQTT publish {}: {}", sub, e);
    }
}

/// MQTT_USER and MQTT_PASS from a KEY=value file.
fn read_credentials(path: &str) -> Result<(String, String), String> {
    let text = std::fs::read_to_string(path).map_err(|e| e.to_string())?;
    let value = |key: &str| {
        text.lines()
            .filter_map(|line| line.trim().strip_prefix("export ").or(Some(line.trim())))
            .find_map(|line| line.strip_prefix(key)?.strip_prefix('='))
            .map(|v| v.trim().trim_matches(|c| c == '"' || c == '\'').to_string())
            .ok_or(format!("no {} in the file", key))
    };
    Ok((value("MQTT_USER")?, value("MQTT_PASS")?))
}
