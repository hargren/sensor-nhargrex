//! Basement sensor: a BME280 (temperature, humidity, pressure) on I2C, published to the
//! Raspberry Pi's Mosquitto broker every `interval_s` seconds.
//!
//! Topics (both retained, so a new subscriber gets the latest straight away):
//!   home/<device>/state   {"temp_c":19.42,"temp_f":66.96,"humidity":45.1,"pressure_hpa":1012.3,"rssi":-58,"uptime_s":1234}
//!   home/<device>/status  "online", or "offline" (sent by the broker if the board vanishes)
//!
//! Wiring (BME280 breakout -> ESP32-S3 DevKitC-1): VCC -> 3V3, GND -> GND, SDA -> GPIO4, SCL -> GPIO5.
//! Readings are logged over USB even without Wi-Fi, so the sensor can be checked on its own.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use anyhow::{anyhow, bail, Result};
use bme280::i2c::BME280;
use esp_idf_svc::eventloop::EspSystemEventLoop;
use esp_idf_svc::hal::delay::{Delay, FreeRtos, BLOCK};
use esp_idf_svc::hal::i2c::{I2cConfig, I2cDriver};
use esp_idf_svc::hal::peripherals::Peripherals;
use esp_idf_svc::hal::reset::restart;
use esp_idf_svc::hal::units::FromValueType;
use esp_idf_svc::mqtt::client::{EspMqttClient, EventPayload, LwtConfiguration, MqttClientConfiguration, QoS};
use esp_idf_svc::nvs::EspDefaultNvsPartition;
use esp_idf_svc::sys::{esp, esp_wifi_sta_get_ap_info, wifi_ap_record_t};
use esp_idf_svc::wifi::{AuthMethod, BlockingWifi, ClientConfiguration, Configuration, EspWifi};

/// Settings from cfg.toml, compiled in by build.rs (defaults are there too).
struct Config {
    wifi_ssid: &'static str,
    wifi_psk: &'static str,
    mqtt_url: &'static str,
    mqtt_user: &'static str,
    mqtt_pass: &'static str,
    device: &'static str,
    interval_s: u64,
}

const CONFIG: Config = Config {
    wifi_ssid: env!("CFG_WIFI_SSID"),
    wifi_psk: env!("CFG_WIFI_PSK"),
    mqtt_url: env!("CFG_MQTT_URL"),
    mqtt_user: env!("CFG_MQTT_USER"),
    mqtt_pass: env!("CFG_MQTT_PASS"),
    device: env!("CFG_DEVICE"),
    interval_s: parse_u64(env!("CFG_INTERVAL_S")),
};

const fn parse_u64(s: &str) -> u64 {
    let b = s.as_bytes();
    let (mut i, mut n) = (0, 0u64);
    while i < b.len() {
        assert!(b[i].is_ascii_digit(), "interval_s must be a whole number");
        n = n * 10 + (b[i] - b'0') as u64;
        i += 1;
    }
    n
}

/// Restart the board if Wi-Fi stays down this long (a fresh start usually fixes a stuck radio).
const WIFI_RESTART_AFTER: Duration = Duration::from_secs(10 * 60);
/// Restart the board after this many failed sensor reads in a row.
const SENSOR_RESTART_AFTER: u32 = 10;

fn main() -> Result<()> {
    // It is necessary to call this function once. Otherwise, some patches to the runtime
    // implemented by esp-idf-sys might not link properly. See https://github.com/esp-rs/esp-idf-template/issues/71
    esp_idf_svc::sys::link_patches();
    esp_idf_svc::log::EspLogger::initialize_default();
    let started = Instant::now();
    log::info!("sensor-esp32 {} starting, device '{}'", env!("CARGO_PKG_VERSION"), CONFIG.device);

    let p = Peripherals::take()?;
    let sysloop = EspSystemEventLoop::take()?;
    let nvs = EspDefaultNvsPartition::take()?;

    // --- Sensor
    let i2c = I2cDriver::new(p.i2c0, p.pins.gpio4, p.pins.gpio5, &I2cConfig::new().baudrate(100.kHz().into()))?;
    let mut sensor = Sensor::new(i2c)?;

    // --- Wi-Fi (failure is not fatal: readings are still logged, and it keeps retrying)
    let mut wifi = BlockingWifi::wrap(EspWifi::new(p.modem, sysloop.clone(), Some(nvs))?, sysloop)?;
    wifi.set_configuration(&Configuration::Client(ClientConfiguration {
        ssid: CONFIG.wifi_ssid.try_into().map_err(|_| anyhow!("wifi_ssid is too long"))?,
        password: CONFIG.wifi_psk.try_into().map_err(|_| anyhow!("wifi_psk is too long"))?,
        auth_method: if CONFIG.wifi_psk.is_empty() { AuthMethod::None } else { AuthMethod::WPA2Personal },
        ..Default::default()
    }))?;
    wifi.start()?;
    let mac = wifi.wifi().sta_netif().get_mac()?;
    log::info!("Wi-Fi MAC {}", mac.iter().map(|b| format!("{b:02x}")).collect::<Vec<_>>().join(":"));
    if CONFIG.wifi_ssid.is_empty() {
        log::warn!("No wifi_ssid in cfg.toml: logging readings only");
    } else if let Err(e) = connect_wifi(&mut wifi) {
        log::warn!("Wi-Fi: {e}; will retry");
    }

    // --- MQTT (the client reconnects by itself; `connected` tracks its state)
    let state_topic = format!("home/{}/state", CONFIG.device);
    let status_topic = format!("home/{}/status", CONFIG.device);
    let connected = Arc::new(AtomicBool::new(false));
    let flag = connected.clone();
    let mut mqtt = EspMqttClient::new_cb(
        CONFIG.mqtt_url,
        &MqttClientConfiguration {
            client_id: Some(CONFIG.device),
            username: Some(CONFIG.mqtt_user),
            password: Some(CONFIG.mqtt_pass),
            lwt: Some(LwtConfiguration { topic: &status_topic, payload: b"offline", qos: QoS::AtLeastOnce, retain: true }),
            keep_alive_interval: Some(Duration::from_secs(30)),
            reconnect_timeout: Some(Duration::from_secs(10)),
            ..Default::default()
        },
        move |event| match event.payload() {
            EventPayload::Connected(_) => {
                log::info!("MQTT connected");
                flag.store(true, Ordering::SeqCst);
            }
            EventPayload::Disconnected => {
                log::warn!("MQTT disconnected");
                flag.store(false, Ordering::SeqCst);
            }
            EventPayload::Error(e) => log::warn!("MQTT error: {e:?}"),
            _ => {}
        },
    )?;
    // Give the first connection a moment, so the first reading is published rather than only logged.
    for _ in 0..20 {
        if connected.load(Ordering::SeqCst) {
            break;
        }
        FreeRtos::delay_ms(500);
    }

    let mut announced = false;
    let mut wifi_down_since: Option<Instant> = None;
    let mut sensor_failures = 0;
    loop {
        // Wi-Fi: reconnect if it dropped; restart the board if it stays down.
        if !CONFIG.wifi_ssid.is_empty() && !wifi.is_connected().unwrap_or(false) {
            let since = *wifi_down_since.get_or_insert_with(Instant::now);
            if since.elapsed() > WIFI_RESTART_AFTER {
                log::error!("Wi-Fi down for {} s: restarting", since.elapsed().as_secs());
                restart();
            }
            match connect_wifi(&mut wifi) {
                Ok(()) => wifi_down_since = None,
                Err(e) => log::warn!("Wi-Fi: {e}; will retry"),
            }
        }

        // Presence: say "online" after every (re)connection, replacing the broker's "offline".
        let up = connected.load(Ordering::SeqCst);
        if up && !announced {
            announced = mqtt.publish(&status_topic, QoS::AtLeastOnce, true, b"online").is_ok();
        } else if !up {
            announced = false;
        }

        match sensor.read() {
            Ok(r) => {
                sensor_failures = 0;
                let json = r.json(rssi(), started.elapsed().as_secs());
                log::info!("{json}");
                if up {
                    if let Err(e) = mqtt.publish(&state_topic, QoS::AtLeastOnce, true, json.as_bytes()) {
                        log::warn!("MQTT publish: {e:?}");
                    }
                }
            }
            Err(e) => {
                sensor_failures += 1;
                log::error!("BME280 read failed ({sensor_failures} in a row): {e}");
                if sensor_failures >= SENSOR_RESTART_AFTER {
                    restart();
                }
            }
        }

        FreeRtos::delay_ms((CONFIG.interval_s * 1000) as u32);
    }
}

fn connect_wifi(wifi: &mut BlockingWifi<EspWifi<'static>>) -> Result<()> {
    wifi.connect()?;
    wifi.wait_netif_up()?;
    let ip = wifi.wifi().sta_netif().get_ip_info()?;
    log::info!("Wi-Fi connected to '{}', IP {}", CONFIG.wifi_ssid, ip.ip);
    Ok(())
}

/// Signal strength of the Wi-Fi connection in dBm (about -50 is great, below -80 is poor).
fn rssi() -> Option<i8> {
    let mut ap = wifi_ap_record_t::default();
    esp!(unsafe { esp_wifi_sta_get_ap_info(&mut ap) }).ok().map(|_| ap.rssi)
}

struct Reading {
    temp_c: f32,
    humidity: f32,
    pressure_hpa: f32,
}

impl Reading {
    fn json(&self, rssi: Option<i8>, uptime_s: u64) -> String {
        format!(
            r#"{{"temp_c":{:.2},"temp_f":{:.2},"humidity":{:.1},"pressure_hpa":{:.1},"rssi":{},"uptime_s":{}}}"#,
            self.temp_c,
            self.temp_c * 9.0 / 5.0 + 32.0,
            self.humidity,
            self.pressure_hpa,
            rssi.map_or_else(|| "null".to_string(), |r| r.to_string()),
            uptime_s,
        )
    }
}

struct Sensor {
    bme: BME280<I2cDriver<'static>>,
    delay: Delay,
}

impl Sensor {
    /// Finds the sensor at 0x76 or 0x77 and checks it really is a BME280 (cheap boards are
    /// often a BMP280, which has no humidity).
    fn new(mut i2c: I2cDriver<'static>) -> Result<Self> {
        let mut found = None;
        for addr in [0x76u8, 0x77] {
            let mut id = [0u8];
            if i2c.write_read(addr, &[0xD0], &mut id, BLOCK).is_ok() {
                found = Some((addr, id[0]));
                break;
            }
        }
        let Some((addr, id)) = found else {
            bail!("no sensor at I2C 0x76 or 0x77: check the wiring (SDA GPIO4, SCL GPIO5, 3V3, GND)");
        };
        match id {
            0x60 => log::info!("BME280 found at 0x{addr:02x}"),
            0x58 => bail!("the sensor at 0x{addr:02x} is a BMP280 (chip id 0x58): no humidity"),
            other => bail!("unknown chip id 0x{other:02x} at 0x{addr:02x} (a BME280 is 0x60)"),
        }
        let mut delay = Delay::new_default();
        let mut bme = if addr == 0x76 { BME280::new_primary(i2c) } else { BME280::new_secondary(i2c) };
        bme.init(&mut delay).map_err(|e| anyhow!("BME280 init: {e:?}"))?;
        // The first measurement after a reset returns the chip's power-on register values
        // (seen as 23.4 °C, 87 %, 673 hPa), so take one and throw it away.
        let _ = bme.measure(&mut delay);
        Ok(Self { bme, delay })
    }

    fn read(&mut self) -> Result<Reading> {
        let m = self.bme.measure(&mut self.delay).map_err(|e| anyhow!("{e:?}"))?;
        let r = Reading { temp_c: m.temperature, humidity: m.humidity, pressure_hpa: m.pressure / 100.0 };
        // The BME280's working range: anything outside it is a bad read, not the weather.
        if !(-40.0..=85.0).contains(&r.temp_c)
            || !(0.0..=100.0).contains(&r.humidity)
            || !(300.0..=1100.0).contains(&r.pressure_hpa)
        {
            bail!("reading out of range: {:.2} °C, {:.1} %, {:.1} hPa", r.temp_c, r.humidity, r.pressure_hpa);
        }
        Ok(r)
    }
}
