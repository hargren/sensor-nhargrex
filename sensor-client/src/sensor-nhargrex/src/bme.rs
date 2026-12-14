//
// The garage BME280 (temperature, humidity, pressure) on the Pi's I2C bus 1: pin 1 3.3 V, pin 3 SDA,
// pin 5 SCL, pin 6 GND. Read for MQTT (garage-climate). Like the ESP32 firmware, it looks for the
// chip until found and checks it's a BME280, throws away the first measurement after setting it up,
// rejects readings outside the sensor's range or exactly the same three times in a row (frozen), and
// sets it up again after a failed read.
//
// The sensor runs at 1x oversampling with no filter (a measurement takes under 10 ms). The driver's
// plain init() uses 16x pressure (40-46 ms) but measure() reads after 40 ms, and a measure() that
// starts while one is still running soft-resets the chip, clearing the oversampling settings: every
// later measurement is then skipped and returns the chip's power-on values for good (frozen).
//
use std::thread::sleep;
use std::time::Duration;

use bme280::i2c::BME280;
use bme280::Configuration;
use rppal::hal::Delay;
use rppal::i2c::I2c;

pub struct Reading {
    pub temp_c: f32,
    pub humidity: f32,
    pub pressure_hpa: f32,
}

pub struct Climate {
    bme: Option<BME280<I2c>>,
    ready: bool, // set up since it was found or last failed
    delay: Delay,
    last: Option<(f32, f32, f32)>, // the last reading, and how many in a row were exactly the same
    repeats: u32,
}

/// Exactly the same reading this many more times in a row means the sensor isn't measuring.
const FROZEN_AFTER: u32 = 2;

impl Climate {
    pub fn new() -> Self {
        Self { bme: None, ready: false, delay: Delay::new(), last: None, repeats: 0 }
    }

    pub fn read(&mut self) -> Result<Reading, String> {
        if self.bme.is_none() {
            let mut i2c = I2c::new().map_err(|e| format!("I2C bus: {}", e))?;
            let addr = find(&mut i2c)?;
            self.bme = Some(if addr == 0x76 { BME280::new_primary(i2c) } else { BME280::new_secondary(i2c) });
            self.ready = false;
        }
        let bme = self.bme.as_mut().ok_or("no sensor")?;
        if !self.ready {
            bme.init_with_config(&mut self.delay, Configuration::default())
                .map_err(|e| format!("BME280 setup failed ({:?})", e))?;
            let _ = bme.measure(&mut self.delay); // thrown away; then a pause so it has surely finished
            sleep(Duration::from_millis(100));
            self.ready = true;
            self.last = None;
            self.repeats = 0;
        }
        let m = match bme.measure(&mut self.delay) {
            Ok(m) => m,
            Err(e) => {
                self.ready = false;
                return Err(format!("BME280 read failed ({:?})", e));
            }
        };
        let values = (m.temperature, m.humidity, m.pressure);
        if self.last == Some(values) {
            self.repeats += 1;
        } else {
            self.last = Some(values);
            self.repeats = 0;
        }
        if self.repeats >= FROZEN_AFTER {
            self.ready = false;
            return Err(format!("BME280 readings frozen (the same {} times in a row): setting it up again", self.repeats + 1));
        }
        let r = Reading { temp_c: m.temperature, humidity: m.humidity, pressure_hpa: m.pressure / 100.0 };
        if !(-40.0..=85.0).contains(&r.temp_c)
            || !(0.0..=100.0).contains(&r.humidity)
            || !(300.0..=1100.0).contains(&r.pressure_hpa)
        {
            self.ready = false;
            return Err(format!(
                "reading out of range: {:.2} °C, {:.1} %, {:.1} hPa",
                r.temp_c, r.humidity, r.pressure_hpa
            ));
        }
        Ok(r)
    }
}

/// Looks for the sensor at 0x76 and 0x77 and checks it really is a BME280 (a BMP280 has no
/// humidity). Returns its address.
fn find(i2c: &mut I2c) -> Result<u16, String> {
    for addr in [0x76u16, 0x77] {
        if i2c.set_slave_address(addr).is_err() {
            continue;
        }
        let mut id = [0u8];
        if i2c.write_read(&[0xD0], &mut id).is_ok() {
            return match id[0] {
                0x60 => {
                    log::info!("BME280 found at 0x{:02x}", addr);
                    Ok(addr)
                }
                0x58 => Err(format!("found a BMP280 at 0x{:02x}, which has no humidity", addr)),
                other => Err(format!("unknown chip 0x{:02x} at 0x{:02x} (a BME280 is 0x60)", other, addr)),
            };
        }
    }
    Err("BME280 not found (check the wiring: pin 1 3.3 V, pin 3 SDA, pin 5 SCL, pin 6 GND)".to_string())
}
