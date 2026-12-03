fn main() {
    settings();
    embuild::espidf::sysenv::output();
}

/// Settings from cfg.toml (git-ignored; see cfg.toml.example), passed to the firmware as
/// compile-time values read with `env!("CFG_...")` in main.rs.
fn settings() {
    // Build scripts run in the package folder, so this is sensor-esp32/cfg.toml.
    println!("cargo:rerun-if-changed=cfg.toml");
    let text = std::fs::read_to_string("cfg.toml").unwrap_or_else(|_| {
        println!("cargo:warning=no cfg.toml (copy cfg.toml.example): building with defaults, no Wi-Fi");
        String::new()
    });
    let table: toml::Table = text.parse().unwrap_or_else(|e| panic!("cfg.toml: {e}"));
    let section = match table.get("sensor-esp32") {
        Some(toml::Value::Table(t)) => t.clone(),
        Some(_) => panic!("cfg.toml: [sensor-esp32] must be a section"),
        None => toml::Table::new(),
    };
    let known = ["wifi_ssid", "wifi_psk", "mqtt_url", "mqtt_user", "mqtt_pass", "device", "interval_s"];
    if let Some(k) = section.keys().find(|k| !known.contains(&k.as_str())) {
        panic!("cfg.toml: unknown setting '{k}'");
    }
    for (key, default) in [
        ("wifi_ssid", ""),
        ("wifi_psk", ""),
        ("mqtt_url", "mqtt://192.168.1.238:1883"),
        ("mqtt_user", "basement"),
        ("mqtt_pass", ""),
        ("device", "basement"),
        ("interval_s", "60"),
    ] {
        let value = match section.get(key) {
            None => default.to_string(),
            Some(toml::Value::String(s)) => s.clone(),
            Some(toml::Value::Integer(i)) if key == "interval_s" && *i > 0 => i.to_string(),
            Some(_) => panic!("cfg.toml: '{key}' has the wrong type"),
        };
        println!("cargo:rustc-env=CFG_{}={}", key.to_uppercase(), value);
    }
}
