//! Sensor board: an ESP32-S3 with a BME280 (temperature, humidity, pressure) on I2C, publishing to
//! a hub's Mosquitto broker every `interval_s` seconds for sensor-bridge (see sensor-bridge/README.md).
//! <board> is cfg.toml's `device`, e.g. basement or garage. The broker can be given by name
//! (e.g. mqtt://az-hub.local:1883, found by mDNS), so the board works on any network the hub is on.
//!
//! Topics (all retained, so a new subscriber gets the latest straight away):
//!   home/<board>/status          "online", or "offline" (sent by the broker if the board vanishes)
//!   home/<board>/info            {"mac":"..","ip":"..","firmware":"0.3.0.120","chip":"esp32s3","reset":"PowerOn"}
//!   home/<board>/climate/state   {"temp_c":19.42,"temp_f":66.96,"humidity":45.1,"pressure_hpa":1012.3,"rssi":-58,"uptime_s":1234,"ts":1797000000}
//!   home/<board>/climate/status  "ok", or "error: <reason>" (e.g. the BME280 isn't found)
//!
//! Over-the-air update (ota/README.md): the hub publishes "<url> <sha256> <version>" (not retained)
//! on home/<board>/cmd/ota; the board downloads the image into its other app slot, checks it,
//! restarts into it, and reports progress on home/<board>/ota (not retained). A new image is on
//! trial until it reaches the broker; if it can't within OTA_TRIAL, the board goes back to the old one.
//!
//! Wiring (BME280 breakout -> ESP32-S3 DevKitC-1): VCC -> 3V3, GND -> GND, SDA -> GPIO4, SCL -> GPIO5.
//! Readings are logged over USB even without Wi-Fi, so the sensor can be checked on its own. The
//! board keeps running without the sensor: it reports the error and keeps looking for it.

use std::ffi::CString;
use std::net::{Ipv4Addr, SocketAddr, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{anyhow, bail, Result};
use bme280::i2c::BME280;
use bme280::Configuration as BmeConfig;
use esp_idf_svc::eventloop::EspSystemEventLoop;
use esp_idf_svc::handle::RawHandle;
use esp_idf_svc::hal::delay::{Delay, FreeRtos, BLOCK};
use esp_idf_svc::hal::i2c::{I2cConfig, I2cDriver};
use esp_idf_svc::hal::peripherals::Peripherals;
use esp_idf_svc::hal::reset::{restart, ResetReason};
use esp_idf_svc::hal::units::FromValueType;
use esp_idf_svc::http::client::{Configuration as HttpConfig, EspHttpConnection};
use esp_idf_svc::http::Method;
use esp_idf_svc::mqtt::client::{EspMqttClient, EventPayload, LwtConfiguration, MqttClientConfiguration, QoS};
use esp_idf_svc::nvs::{EspDefaultNvsPartition, EspNvs, NvsDefault};
use esp_idf_svc::ota::{EspOta, SlotState};
use esp_idf_svc::sntp::EspSntp;
use esp_idf_svc::sys::{esp, esp_netif_set_hostname, esp_wifi_sta_get_ap_info, wifi_ap_record_t};
use sha2::{Digest, Sha256};
use esp_idf_svc::wifi::{AuthMethod, BlockingWifi, ClientConfiguration, Configuration, EspWifi};

/// Settings from cfg.toml, compiled in by build.rs (defaults are there too).
struct Config {
    mqtt_url: &'static str,
    mqtt_user: &'static str,
    mqtt_pass: &'static str,
    device: &'static str,
    interval_s: u64,
}

const CONFIG: Config = Config {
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

// WIFI_NETWORKS: the (ssid, psk) pairs from cfg.toml, written by build.rs.
include!(concat!(env!("OUT_DIR"), "/wifi_networks.rs"));

/// a.b.c from Cargo.toml, then the repo's commit count (build.rs).
const FIRMWARE: &str = concat!(env!("CARGO_PKG_VERSION"), ".", env!("CFG_BUILD"));
/// A new image that hasn't reached the broker by now is given up: the board restarts, and the
/// bootloader goes back to the previous image.
const OTA_TRIAL: Duration = Duration::from_secs(5 * 60);
/// Restart the board if Wi-Fi stays down this long (a fresh start usually fixes a stuck radio).
const WIFI_RESTART_AFTER: Duration = Duration::from_secs(10 * 60);
/// Failed sensor reads in a row before the climate status says "error" (a single miss is not news).
const SENSOR_ERROR_AFTER: u32 = 3;
/// Failed reads in a row, after the sensor had been working, before restarting the board (in case
/// the I2C bus is stuck). A sensor that was never found doesn't restart the board.
const SENSOR_RESTART_AFTER: u32 = 30;
/// Exactly the same reading this many more times in a row means the sensor isn't measuring.
const FROZEN_AFTER: u32 = 2;
/// While the broker can't be reached, look its name up again this often (the hub's address may
/// have changed, e.g. a new DHCP lease after a power cut).
const BROKER_RECHECK: Duration = Duration::from_secs(2 * 60);
/// Where the broker's last known address is kept (NVS namespace and key), for when its name can't
/// be looked up (mDNS can miss, e.g. while the hub is still starting after a power cut).
const NVS_NAMESPACE: &str = "sensor";
const NVS_BROKER_IP: &str = "broker_ip";

fn main() -> Result<()> {
    // It is necessary to call this function once. Otherwise, some patches to the runtime
    // implemented by esp-idf-sys might not link properly. See https://github.com/esp-rs/esp-idf-template/issues/71
    esp_idf_svc::sys::link_patches();
    esp_idf_svc::log::EspLogger::initialize_default();
    let started = Instant::now();
    let reset = format!("{:?}", ResetReason::get()); // "Brownout" here means a poor power supply
    log::info!("sensor-esp32 {FIRMWARE} starting, device '{}', reset reason {reset}", CONFIG.device);

    let p = Peripherals::take()?;
    let sysloop = EspSystemEventLoop::take()?;
    let nvs = EspDefaultNvsPartition::take()?;
    let store = EspNvs::new(nvs.clone(), NVS_NAMESPACE, true)?;
    let (broker_host, broker_port) = broker_host_port(CONFIG.mqtt_url)?;
    let mut ota = EspOta::new()?;
    let running = ota.get_running_slot()?;
    let mut on_trial = running.state == SlotState::Unverified;
    log::info!("Running from {} ({:?})", running.label, running.state);
    if on_trial {
        log::warn!("This firmware is new: on trial until it reaches the broker");
    }

    // --- Sensor: looked for on the first read, and again on every read until it's found
    let i2c = I2cDriver::new(p.i2c0, p.pins.gpio4, p.pins.gpio5, &I2cConfig::new().baudrate(100.kHz().into()))?;
    let mut climate = Climate::new(i2c);

    // --- Wi-Fi (failure is not fatal: readings are still logged, and it keeps retrying)
    let mut wifi = BlockingWifi::wrap(EspWifi::new(p.modem, sysloop.clone(), Some(nvs))?, sysloop)?;
    let (ssid, psk) = WIFI_NETWORKS.first().copied().unwrap_or(("", ""));
    wifi.set_configuration(&client_config(ssid, psk)?)?;
    // The name the board shows under in the router's client list: sensor-<device>.
    let hostname = CString::new(format!("sensor-{}", CONFIG.device))?;
    if let Err(e) = esp!(unsafe { esp_netif_set_hostname(wifi.wifi().sta_netif().handle(), hostname.as_ptr()) }) {
        log::warn!("Hostname: {e}");
    }
    wifi.start()?;
    let mac = wifi.wifi().sta_netif().get_mac()?.iter().map(|b| format!("{b:02x}")).collect::<Vec<_>>().join(":");
    log::info!("Wi-Fi MAC {mac}");
    if WIFI_NETWORKS.is_empty() {
        log::warn!("No Wi-Fi networks in cfg.toml: logging readings only");
    } else if let Err(e) = connect_wifi(&mut wifi) {
        log::warn!("Wi-Fi: {e}; will retry");
    }

    // --- Clock (SNTP), so readings carry the time they were taken once it's set
    let _sntp = EspSntp::new_default().map_err(|e| log::warn!("SNTP: {e}")).ok();

    // --- MQTT. The broker is found by name (mqtt_url's host, e.g. az-hub.local, looked up by mDNS),
    // or its last known address if the name can't be found. The client is made once the broker's
    // address is known, and made again if the address changes; otherwise it reconnects by itself.
    let base = format!("home/{}", CONFIG.device);
    let status_topic = format!("{base}/status");
    let info_topic = format!("{base}/info");
    let state_topic = format!("{base}/climate/state");
    let sensor_status_topic = format!("{base}/climate/status");
    let ota_cmd_topic = format!("{base}/cmd/ota");
    let ota_topic = format!("{base}/ota");
    let ota_request: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None)); // set by the client's callback
    let connected = Arc::new(AtomicBool::new(false));
    // Set on every (re)connection, by the client's callback: say "online" again then. The broker may
    // have published the board's "offline" will meanwhile (e.g. its old session, after the hub
    // restarted), and a reconnection can come and go between two readings unnoticed otherwise.
    let announce = Arc::new(AtomicBool::new(false));
    let mut mqtt: Option<EspMqttClient<'static>> = None;
    let mut broker_ip: Option<Ipv4Addr> = None; // the address the client uses
    let mut broker_down_since: Option<Instant> = None;
    let mut broker_checked: Option<Instant> = None;

    let mut announce_again = false; // the last announcement failed: try at the next reading
    let mut wifi_down_since: Option<Instant> = None;
    let mut failures = 0;
    let mut ever_read = false;
    let mut sensor_status: Option<String> = None; // what the climate status should say
    let mut published_status: Option<String> = None; // what it says on the broker
    loop {
        // Wi-Fi: reconnect if it dropped; restart the board if it stays down.
        if !WIFI_NETWORKS.is_empty() && !wifi.is_connected().unwrap_or(false) {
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

        // Broker: find it when there's no client yet, and look again while it can't be reached.
        if connected.load(Ordering::SeqCst) {
            broker_down_since = None;
        } else {
            broker_down_since.get_or_insert_with(Instant::now);
        }
        let recheck = |t: Option<Instant>| t.is_some_and(|t| t.elapsed() >= BROKER_RECHECK);
        let look = mqtt.is_none()
            || (recheck(broker_down_since) && (broker_checked.is_none() || recheck(broker_checked)));
        if look && wifi.is_connected().unwrap_or(false) {
            broker_checked = Some(Instant::now());
            match find_broker(broker_host, broker_port, &store) {
                Some(ip) if mqtt.is_none() || broker_ip != Some(ip) => {
                    mqtt = None; // the old client (if any) goes first
                    match new_mqtt(ip, broker_port, &connected, &announce, &status_topic, &ota_cmd_topic, &ota_request) {
                        Ok(client) => {
                            mqtt = Some(client);
                            broker_ip = Some(ip);
                            // A moment to connect, so this reading is published rather than only logged.
                            for _ in 0..20 {
                                if connected.load(Ordering::SeqCst) {
                                    break;
                                }
                                FreeRtos::delay_ms(500);
                            }
                        }
                        Err(e) => log::warn!("MQTT client: {e}"),
                    }
                }
                Some(_) => {} // same address: the client keeps retrying by itself
                None => log::warn!("No address for the broker yet; will look again"),
            }
        }

        // After every (re)connection: "online" (replacing the broker's "offline"), the board's
        // info, and the sensor status again.
        let up = connected.load(Ordering::SeqCst);
        if up && (announce.swap(false, Ordering::SeqCst) || announce_again) {
            let ip = wifi.wifi().sta_netif().get_ip_info().map(|i| i.ip.to_string()).unwrap_or_default();
            let info = format!(
                r#"{{"mac":"{mac}","ip":"{ip}","firmware":"{FIRMWARE}","chip":"esp32s3","reset":"{reset}"}}"#
            );
            let ok = publish(&mut mqtt, &status_topic, b"online") && publish(&mut mqtt, &info_topic, info.as_bytes());
            announce_again = !ok;
            published_status = None;
            if let Some(client) = mqtt.as_mut() {
                if let Err(e) = client.subscribe(&ota_cmd_topic, QoS::AtLeastOnce) {
                    log::warn!("MQTT subscribe to {ota_cmd_topic}: {e:?}");
                }
            }
            // Reached the broker: a new image has proved itself.
            if ok && on_trial {
                match ota.mark_running_slot_valid() {
                    Ok(()) => {
                        log::info!("Firmware {FIRMWARE} confirmed: keeping it");
                        notify(&mut mqtt, &ota_topic, &format!("running {FIRMWARE}"));
                        on_trial = false;
                    }
                    Err(e) => log::warn!("Couldn't confirm the new firmware: {e}"),
                }
            }
        }
        if on_trial && started.elapsed() > OTA_TRIAL {
            log::error!("New firmware hasn't reached the broker in {} s: going back", OTA_TRIAL.as_secs());
            restart(); // the bootloader rolls back an image left on trial
        }

        // An update from the hub.
        let request = ota_request.lock().map(|mut r| r.take()).unwrap_or(None);
        if let Some(request) = request {
            match OtaRequest::parse(&request) {
                Err(e) => log::warn!("Update request ignored: {e}"),
                Ok(req) if req.version == FIRMWARE => {
                    log::info!("Update request for {FIRMWARE}, which is running: ignored");
                    notify(&mut mqtt, &ota_topic, &format!("already running {FIRMWARE}"));
                }
                Ok(req) => {
                    log::info!("Updating {FIRMWARE} -> {} from {}", req.version, req.url);
                    notify(&mut mqtt, &ota_topic, &format!("downloading {}", req.version));
                    match update(&mut ota, &req) {
                        Ok(bytes) => {
                            log::info!("Update written ({bytes} bytes, checksum OK): restarting");
                            notify(&mut mqtt, &ota_topic, &format!("installed {} ({bytes} bytes): restarting", req.version));
                            FreeRtos::delay_ms(1000); // let the message go out
                            restart();
                        }
                        Err(e) => {
                            log::error!("Update failed: {e}");
                            notify(&mut mqtt, &ota_topic, &format!("failed: {e}"));
                        }
                    }
                }
            }
        }

        match climate.read() {
            Ok(r) => {
                failures = 0;
                ever_read = true;
                sensor_status = Some("ok".to_string());
                let json = r.json(rssi(), started.elapsed().as_secs(), unix_time());
                log::info!("{json}");
                if up {
                    publish(&mut mqtt, &state_topic, json.as_bytes());
                }
            }
            Err(e) => {
                failures += 1;
                log::error!("Climate sensor ({failures} in a row): {e}");
                if failures >= SENSOR_ERROR_AFTER {
                    sensor_status = Some(format!("error: {e}"));
                }
                if ever_read && failures >= SENSOR_RESTART_AFTER {
                    log::error!("The sensor stopped responding: restarting");
                    restart();
                }
            }
        }

        if up && sensor_status.is_some() && sensor_status != published_status {
            let status = sensor_status.clone().unwrap_or_default();
            if publish(&mut mqtt, &sensor_status_topic, status.as_bytes()) {
                log::info!("Climate status: {status}");
                published_status = sensor_status.clone();
            }
        }

        // Wait for the next reading, but not past a (re)connection (announce at once) or an update.
        for _ in 0..CONFIG.interval_s {
            if announce.load(Ordering::SeqCst) || ota_request.lock().map(|r| r.is_some()).unwrap_or(false) {
                break;
            }
            FreeRtos::delay_ms(1000);
        }
    }
}

fn client_config(ssid: &str, psk: &str) -> Result<Configuration> {
    Ok(Configuration::Client(ClientConfiguration {
        ssid: ssid.try_into().map_err(|_| anyhow!("Wi-Fi name '{ssid}' is too long"))?,
        password: psk.try_into().map_err(|_| anyhow!("Wi-Fi password for '{ssid}' is too long"))?,
        auth_method: if psk.is_empty() { AuthMethod::None } else { AuthMethod::WPA2Personal },
        ..Default::default()
    }))
}

/// Join the strongest configured network in range (or, if a scan finds none of them, try each in
/// the order cfg.toml lists them: a network may not answer scans).
fn connect_wifi(wifi: &mut BlockingWifi<EspWifi<'static>>) -> Result<()> {
    let mut last = anyhow!("no Wi-Fi networks in cfg.toml");
    for (ssid, psk) in wifi_candidates(wifi) {
        wifi.set_configuration(&client_config(ssid, psk)?)?;
        match wifi.connect().and_then(|()| wifi.wait_netif_up()) {
            Ok(()) => {
                let ip = wifi.wifi().sta_netif().get_ip_info()?;
                log::info!("Wi-Fi connected to '{ssid}', IP {}", ip.ip);
                return Ok(());
            }
            Err(e) => {
                log::warn!("Wi-Fi '{ssid}': {e}");
                let _ = wifi.disconnect();
                last = anyhow!("couldn't join '{ssid}': {e}");
            }
        }
    }
    Err(last)
}

/// The configured networks to try, strongest signal first.
fn wifi_candidates(wifi: &mut BlockingWifi<EspWifi<'static>>) -> Vec<(&'static str, &'static str)> {
    if WIFI_NETWORKS.len() < 2 {
        return WIFI_NETWORKS.to_vec();
    }
    let found = match wifi.scan() {
        Ok(found) => found,
        Err(e) => {
            log::warn!("Wi-Fi scan: {e}");
            return WIFI_NETWORKS.to_vec();
        }
    };
    let mut seen: Vec<(i8, (&'static str, &'static str))> = WIFI_NETWORKS
        .iter()
        .filter_map(|&n| found.iter().filter(|ap| ap.ssid.as_str() == n.0).map(|ap| ap.signal_strength).max().map(|rssi| (rssi, n)))
        .collect();
    if seen.is_empty() {
        log::warn!("Wi-Fi scan: none of the {} configured networks in range", WIFI_NETWORKS.len());
        return WIFI_NETWORKS.to_vec();
    }
    seen.sort_by(|a, b| b.0.cmp(&a.0));
    log::info!("Wi-Fi in range: {}", seen.iter().map(|(r, n)| format!("'{}' {r} dBm", n.0)).collect::<Vec<_>>().join(", "));
    seen.into_iter().map(|(_, n)| n).collect()
}

/// Host and port from mqtt_url, e.g. "mqtt://az-hub.local:1883" -> ("az-hub.local", 1883).
fn broker_host_port(url: &'static str) -> Result<(&'static str, u16)> {
    let rest = url.strip_prefix("mqtt://").ok_or_else(|| anyhow!("mqtt_url must start with mqtt://"))?;
    let rest = rest.trim_end_matches('/');
    Ok(match rest.rsplit_once(':') {
        Some((host, port)) => (host, port.parse().map_err(|_| anyhow!("mqtt_url has a bad port"))?),
        None => (rest, 1883),
    })
}

/// The broker's address: the host itself if it's an IP address; otherwise its name looked up
/// (names ending in .local by mDNS), remembered in NVS; or, if the lookup fails, the last one
/// remembered.
fn find_broker(host: &str, port: u16, store: &EspNvs<NvsDefault>) -> Option<Ipv4Addr> {
    if let Ok(ip) = host.parse::<Ipv4Addr>() {
        return Some(ip);
    }
    let mut buf = [0u8; 16];
    let last: Option<Ipv4Addr> = store.get_str(NVS_BROKER_IP, &mut buf).ok().flatten().and_then(|s| s.parse().ok());
    let found = match (host, port).to_socket_addrs() {
        Ok(addrs) => addrs.filter_map(|a| if let SocketAddr::V4(v4) = a { Some(*v4.ip()) } else { None }).next(),
        Err(e) => {
            log::warn!("Can't find {host}: {e}");
            None
        }
    };
    match (found, last) {
        (Some(ip), _) => {
            log::info!("Found {host} at {ip}");
            if last != Some(ip) {
                if let Err(e) = store.set_str(NVS_BROKER_IP, &ip.to_string()) {
                    log::warn!("Couldn't remember the broker's address: {e}");
                }
            }
            Some(ip)
        }
        (None, Some(ip)) => {
            log::warn!("Using {host}'s last known address, {ip}");
            Some(ip)
        }
        (None, None) => None,
    }
}

/// An MQTT client for the broker at this address. It reconnects by itself; `connected` follows
/// its state. If the board vanishes, the broker publishes "offline" on `status_topic` (its will).
fn new_mqtt(
    ip: Ipv4Addr,
    port: u16,
    connected: &Arc<AtomicBool>,
    announce: &Arc<AtomicBool>,
    status_topic: &str,
    ota_cmd_topic: &str,
    ota_request: &Arc<Mutex<Option<String>>>,
) -> Result<EspMqttClient<'static>> {
    let url = format!("mqtt://{ip}:{port}");
    log::info!("MQTT broker {url}");
    connected.store(false, Ordering::SeqCst);
    let flag = connected.clone();
    let announce = announce.clone();
    let ota_cmd_topic = ota_cmd_topic.to_string();
    let ota_request = ota_request.clone();
    Ok(EspMqttClient::new_cb(
        &url,
        &MqttClientConfiguration {
            client_id: Some(CONFIG.device),
            username: Some(CONFIG.mqtt_user),
            password: Some(CONFIG.mqtt_pass),
            lwt: Some(LwtConfiguration { topic: status_topic, payload: b"offline", qos: QoS::AtLeastOnce, retain: true }),
            keep_alive_interval: Some(Duration::from_secs(30)),
            reconnect_timeout: Some(Duration::from_secs(10)),
            ..Default::default()
        },
        move |event| match event.payload() {
            EventPayload::Connected(_) => {
                log::info!("MQTT connected");
                flag.store(true, Ordering::SeqCst);
                announce.store(true, Ordering::SeqCst);
            }
            EventPayload::Disconnected => {
                log::warn!("MQTT disconnected");
                flag.store(false, Ordering::SeqCst);
            }
            EventPayload::Error(e) => log::warn!("MQTT error: {e:?}"),
            EventPayload::Received { topic: Some(topic), data, .. } if topic == ota_cmd_topic => {
                let text = String::from_utf8_lossy(data).trim().to_string();
                log::info!("Update request: {text}");
                if let Ok(mut r) = ota_request.lock() {
                    *r = Some(text);
                }
            }
            _ => {}
        },
    )?)
}

/// Publishes a message that isn't kept (update progress): best effort.
fn notify(mqtt: &mut Option<EspMqttClient<'static>>, topic: &str, text: &str) {
    if let Some(client) = mqtt.as_mut() {
        if let Err(e) = client.publish(topic, QoS::AtMostOnce, false, text.as_bytes()) {
            log::warn!("MQTT publish to {topic}: {e:?}");
        }
    }
}

/// An update request from the hub: "<url> <sha256 hex> <version>".
struct OtaRequest {
    url: String,
    sha256: String,
    version: String,
}

impl OtaRequest {
    fn parse(text: &str) -> Result<Self> {
        let parts: Vec<&str> = text.split_whitespace().collect();
        let [url, sha256, version] = parts[..] else { bail!("expected '<url> <sha256> <version>'") };
        if !url.starts_with("http://") {
            bail!("the image's address must start with http://");
        }
        if sha256.len() != 64 || !sha256.bytes().all(|b| b.is_ascii_hexdigit()) {
            bail!("the checksum must be 64 hex digits");
        }
        Ok(Self { url: url.into(), sha256: sha256.to_ascii_lowercase(), version: version.into() })
    }
}

/// Downloads the image into the other app slot, checks its SHA-256 and makes it the one to start
/// next time (on trial). Returns its size. Nothing changes unless the whole image checks out.
fn update(ota: &mut EspOta, req: &OtaRequest) -> Result<usize> {
    let mut conn = EspHttpConnection::new(&HttpConfig {
        timeout: Some(Duration::from_secs(30)),
        buffer_size: Some(4096),
        ..Default::default()
    })?;
    conn.initiate_request(Method::Get, &req.url, &[])?;
    conn.initiate_response()?;
    if conn.status() != 200 {
        bail!("download: HTTP {}", conn.status());
    }
    let mut slot = ota.initiate_update()?;
    let mut hash = Sha256::new();
    let mut buf = vec![0u8; 4096];
    let mut total = 0;
    let result = (|| -> Result<()> {
        loop {
            let n = conn.read(&mut buf)?;
            if n == 0 {
                return Ok(());
            }
            hash.update(&buf[..n]);
            slot.write(&buf[..n])?;
            total += n;
        }
    })();
    if let Err(e) = result {
        let _ = slot.abort();
        return Err(e.context(format!("download stopped after {total} bytes")));
    }
    let got: String = hash.finalize().iter().map(|b| format!("{b:02x}")).collect();
    if got != req.sha256 {
        let _ = slot.abort();
        bail!("checksum mismatch ({total} bytes): the image is damaged or not the one meant");
    }
    slot.complete()?; // checks the image and makes it the boot slot
    Ok(total)
}

/// Publishes a retained message; false if there's no client or it failed.
fn publish(mqtt: &mut Option<EspMqttClient<'static>>, topic: &str, data: &[u8]) -> bool {
    let Some(client) = mqtt.as_mut() else { return false };
    match client.publish(topic, QoS::AtLeastOnce, true, data) {
        Ok(_) => true,
        Err(e) => {
            log::warn!("MQTT publish to {topic}: {e:?}");
            false
        }
    }
}

/// Signal strength of the Wi-Fi connection in dBm (about -50 is great, below -80 is poor).
fn rssi() -> Option<i8> {
    let mut ap = wifi_ap_record_t::default();
    esp!(unsafe { esp_wifi_sta_get_ap_info(&mut ap) }).ok().map(|_| ap.rssi)
}

/// Unix time in seconds, once SNTP has set the clock.
fn unix_time() -> Option<u64> {
    let s = SystemTime::now().duration_since(UNIX_EPOCH).ok()?.as_secs();
    (s > 1_600_000_000).then_some(s)
}

struct Reading {
    temp_c: f32,
    humidity: f32,
    pressure_hpa: f32,
}

impl Reading {
    fn json(&self, rssi: Option<i8>, uptime_s: u64, ts: Option<u64>) -> String {
        format!(
            r#"{{"temp_c":{:.2},"temp_f":{:.2},"humidity":{:.1},"pressure_hpa":{:.1},"rssi":{},"uptime_s":{}{}}}"#,
            self.temp_c,
            self.temp_c * 9.0 / 5.0 + 32.0,
            self.humidity,
            self.pressure_hpa,
            rssi.map_or_else(|| "null".to_string(), |r| r.to_string()),
            uptime_s,
            ts.map_or_else(String::new, |t| format!(r#","ts":{t}"#)),
        )
    }
}

/// The BME280. It's looked for on the I2C bus until found, and set up again after a failed read,
/// so the board keeps running (and reporting) whatever the sensor does.
struct Climate {
    i2c: Option<I2cDriver<'static>>, // the bus, until the sensor is found (then the driver owns it)
    bme: Option<BME280<I2cDriver<'static>>>,
    ready: bool, // set up since it was found or last failed
    delay: Delay,
    /// The last reading (temp, humidity, pressure) and how many in a row were exactly the same.
    last: Option<(f32, f32, f32)>,
    repeats: u32,
}

impl Climate {
    fn new(i2c: I2cDriver<'static>) -> Self {
        Self { i2c: Some(i2c), bme: None, ready: false, delay: Delay::new_default(), last: None, repeats: 0 }
    }

    fn read(&mut self) -> Result<Reading> {
        if self.bme.is_none() {
            let addr = find_bme280(self.i2c.as_mut().ok_or_else(|| anyhow!("no I2C bus"))?)?;
            let i2c = self.i2c.take().ok_or_else(|| anyhow!("no I2C bus"))?;
            self.bme = Some(if addr == 0x76 { BME280::new_primary(i2c) } else { BME280::new_secondary(i2c) });
        }
        let bme = self.bme.as_mut().ok_or_else(|| anyhow!("no sensor"))?;
        if !self.ready {
            // 1x oversampling, no filter (the driver's plain init() uses 16x pressure). A measurement
            // then takes under 10 ms, well inside the 40 ms the driver waits before reading it.
            // With 16x it takes 40-46 ms: the driver could read before it finished (getting the
            // chip's power-on values: 23.4 °C, 87 %, 673 hPa on one chip), and a measure() that
            // starts while one is still running soft-resets the chip, which clears the oversampling
            // settings, so every later measurement is skipped and returns the power-on values for
            // good: frozen readings (21.70 °C, 74.7 %, 696.9 hPa on another chip).
            bme.init_with_config(&mut self.delay, BmeConfig::default())
                .map_err(|e| anyhow!("BME280 setup failed ({e:?})"))?;
            // A warm-up measurement, thrown away, then a pause so it has surely finished.
            let _ = bme.measure(&mut self.delay);
            FreeRtos::delay_ms(100);
            self.ready = true;
            self.last = None;
            self.repeats = 0;
        }
        let m = match bme.measure(&mut self.delay) {
            Ok(m) => m,
            Err(e) => {
                self.ready = false;
                bail!("BME280 read failed ({e:?})");
            }
        };
        // Frozen readings: a sensor that answers but doesn't measure returns the same values every
        // time. Real air (and the sensor's own noise) never gives exactly the same temperature,
        // humidity and pressure minute after minute, so that's a sensor error, not a reading; the
        // sensor is set up again on the next read.
        let values = (m.temperature, m.humidity, m.pressure);
        if self.last == Some(values) {
            self.repeats += 1;
        } else {
            self.last = Some(values);
            self.repeats = 0;
        }
        if self.repeats >= FROZEN_AFTER {
            self.ready = false;
            bail!("BME280 readings frozen (the same {} times in a row): setting it up again", self.repeats + 1);
        }
        let r = Reading { temp_c: m.temperature, humidity: m.humidity, pressure_hpa: m.pressure / 100.0 };
        // The BME280's working range: anything outside it is a bad read, not the weather.
        if !(-40.0..=85.0).contains(&r.temp_c)
            || !(0.0..=100.0).contains(&r.humidity)
            || !(300.0..=1100.0).contains(&r.pressure_hpa)
        {
            self.ready = false;
            bail!("reading out of range: {:.2} °C, {:.1} %, {:.1} hPa", r.temp_c, r.humidity, r.pressure_hpa);
        }
        Ok(r)
    }
}

/// Looks for the sensor at 0x76 and 0x77 and checks it really is a BME280 (cheap boards are often
/// a BMP280, which has no humidity). Returns its address.
fn find_bme280(i2c: &mut I2cDriver<'static>) -> Result<u8> {
    for addr in [0x76u8, 0x77] {
        let mut id = [0u8];
        if i2c.write_read(addr, &[0xD0], &mut id, BLOCK).is_ok() {
            return match id[0] {
                0x60 => {
                    log::info!("BME280 found at 0x{addr:02x}");
                    Ok(addr)
                }
                0x58 => bail!("found a BMP280 at 0x{addr:02x}, which has no humidity"),
                other => bail!("unknown chip 0x{other:02x} at 0x{addr:02x} (a BME280 is 0x60)"),
            };
        }
    }
    bail!("BME280 not found (check the wiring: SDA GPIO4, SCL GPIO5, 3V3, GND)")
}
