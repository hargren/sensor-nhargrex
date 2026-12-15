fn main() {
    settings();
    build_number();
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
    let known = ["wifi_ssid", "wifi_psk", "wifi", "mqtt_url", "mqtt_user", "mqtt_pass", "device", "interval_s"];
    if let Some(k) = section.keys().find(|k| !known.contains(&k.as_str())) {
        panic!("cfg.toml: unknown setting '{k}'");
    }
    wifi_networks(&section);
    for (key, default) in [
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

/// The Wi-Fi networks the board may join: wifi_ssid/wifi_psk (if set) first, then each entry of
/// `wifi = [{ ssid = "...", psk = "..." }, ...]`. Written to OUT_DIR/wifi_networks.rs as
/// WIFI_NETWORKS, a list of (ssid, psk).
fn wifi_networks(section: &toml::Table) {
    let text = |key: &str, v: Option<&toml::Value>| match v {
        None => String::new(),
        Some(toml::Value::String(s)) => s.clone(),
        Some(_) => panic!("cfg.toml: '{key}' must be text"),
    };
    let mut networks = Vec::new();
    let ssid = text("wifi_ssid", section.get("wifi_ssid"));
    if !ssid.is_empty() {
        networks.push((ssid, text("wifi_psk", section.get("wifi_psk"))));
    }
    match section.get("wifi") {
        None => {}
        Some(toml::Value::Array(list)) => {
            for entry in list {
                let toml::Value::Table(t) = entry else { panic!("cfg.toml: each 'wifi' entry must be {{ ssid = \"...\", psk = \"...\" }}") };
                if let Some(k) = t.keys().find(|k| *k != "ssid" && *k != "psk") {
                    panic!("cfg.toml: unknown 'wifi' setting '{k}'");
                }
                networks.push((text("ssid", t.get("ssid")), text("psk", t.get("psk"))));
            }
        }
        Some(_) => panic!("cfg.toml: 'wifi' must be a list"),
    }
    for (ssid, psk) in &networks {
        assert!(!ssid.is_empty() && ssid.len() <= 32, "cfg.toml: Wi-Fi name '{ssid}' must be 1-32 bytes");
        assert!(psk.is_empty() || (8..=64).contains(&psk.len()), "cfg.toml: the password for '{ssid}' must be 8-64 characters");
        if networks.iter().filter(|(s, _)| s == ssid).count() > 1 {
            panic!("cfg.toml: Wi-Fi '{ssid}' is listed twice");
        }
    }
    let items: Vec<String> = networks.iter().map(|(s, p)| format!("({s:?}, {p:?})")).collect();
    let out = std::path::Path::new(&std::env::var("OUT_DIR").unwrap()).join("wifi_networks.rs");
    std::fs::write(out, format!("const WIFI_NETWORKS: &[(&str, &str)] = &[{}];\n", items.join(", "))).unwrap();
}

/// The firmware version's last part: the repo's commit count (as for the Android app's
/// versionCode), so the board reports e.g. 0.3.0.120. Build after committing for it to match.
fn build_number() {
    let git = |args: &[&str]| {
        std::process::Command::new("git").args(args).output().ok()
            .filter(|o| o.status.success())
            .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
    };
    let count = git(&["rev-list", "--count", "HEAD"]).unwrap_or_else(|| "0".into());
    println!("cargo:rustc-env=CFG_BUILD={count}");
    // Again after a commit (the branch's ref file changes, or packed-refs after a gc).
    if let Some(dir) = git(&["rev-parse", "--absolute-git-dir"]) {
        println!("cargo:rerun-if-changed={dir}/HEAD");
        println!("cargo:rerun-if-changed={dir}/packed-refs");
        if let Some(head) = git(&["symbolic-ref", "-q", "HEAD"]) {
            println!("cargo:rerun-if-changed={dir}/{head}");
        }
    }
}
