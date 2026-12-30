package com.nhargrex.sensor.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bed
import androidx.compose.material.icons.filled.DoorFront
import androidx.compose.material.icons.filled.Foundation
import androidx.compose.material.icons.filled.Garage
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Kitchen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.SensorDoor
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warehouse
import androidx.compose.material.icons.filled.Water
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.Yard
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.nhargrex.sensor.data.Device
import com.nhargrex.sensor.data.LowHigh
import com.nhargrex.sensor.data.Place
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

// ----- Icons: the names the Pi's config may use (Material icon names)

fun iconNamed(name: String?): ImageVector? = when (name) {
    "garage" -> Icons.Filled.Garage
    "foundation" -> Icons.Filled.Foundation
    "home" -> Icons.Filled.Home
    "kitchen" -> Icons.Filled.Kitchen
    "bed" -> Icons.Filled.Bed
    "yard" -> Icons.Filled.Yard
    "warehouse" -> Icons.Filled.Warehouse
    "thermostat" -> Icons.Filled.Thermostat
    "sensor_door" -> Icons.Filled.SensorDoor
    "door_front" -> Icons.Filled.DoorFront
    "water_drop" -> Icons.Filled.WaterDrop
    "water" -> Icons.Filled.Water
    "videocam" -> Icons.Filled.Videocam
    "sensors" -> Icons.Filled.Sensors
    "memory" -> Icons.Filled.Memory
    "router" -> Icons.Filled.Router
    else -> null
}

fun deviceIcon(d: Device): ImageVector = iconNamed(d.icon) ?: when {
    d.type == "climate" -> Icons.Filled.Thermostat
    isDoor(d) -> Icons.Filled.SensorDoor
    isCamera(d) -> Icons.Filled.Videocam
    else -> Icons.Filled.Sensors
}

fun placeIcon(p: Place): ImageVector = iconNamed(p.icon) ?: Icons.Filled.Place

// ----- Readings

/** How to show a reading. Readings the app doesn't know show their key and value. [scale] converts
 *  the value as the Pi sends it into [unit]; [chartStep] is what the chart's y axis rounds out to. */
data class ReadingFormat(
    val label: String,
    val unit: String,
    val decimals: Int,
    val scale: Double = 1.0,
    val chartStep: Double = 1.0,
)

/** The Pi sends pressure in hPa (the same as millibars); the app shows inches of mercury. */
const val INHG_PER_HPA = 0.02953

private val READINGS = mapOf(
    "temp_f" to ReadingFormat("Temperature", "°F", 1),
    "temp_c" to ReadingFormat("Temperature", "°C", 1),
    "humidity" to ReadingFormat("Humidity", "%", 0),
    "pressure_hpa" to ReadingFormat("Pressure", "inHg", 2, scale = INHG_PER_HPA, chartStep = 0.1),
    "flow_lpm" to ReadingFormat("Flow", "L/min", 1),
    "total_l" to ReadingFormat("Water used", "L", 0),
    "open" to ReadingFormat("Door", "", 0),
)
private val ORDER = listOf("temp_f", "temp_c", "humidity", "pressure_hpa", "flow_lpm", "total_l")

fun readingFormat(key: String): ReadingFormat =
    READINGS[key] ?: ReadingFormat(key.replace('_', ' ').replaceFirstChar { it.uppercase() }, "", 1)

fun formatReading(key: String, value: Double): String {
    val f = readingFormat(key)
    val number = "%.${f.decimals}f".format(value * f.scale)
    return when {
        f.unit.isEmpty() -> number
        f.unit == "%" || f.unit.startsWith("°") -> number + f.unit
        else -> "$number ${f.unit}"
    }
}

/** The readings to show as numbers, in a sensible order; °C is left out when there is °F, and the
 *  door's and camera's states are shown in words instead. */
fun shownReadings(readings: Map<String, Double>): List<Pair<String, Double>> =
    readings.filterKeys { !(it == "temp_c" && "temp_f" in readings) && it != "open" && it != "recording" }
        .toList()
        .sortedBy { (k, _) -> ORDER.indexOf(k).let { if (it < 0) ORDER.size else it } }

// ----- Pressure trend: the change over the last 3 hours (worked out by sensor-bridge), in the
// usual barometer terms

data class PressureTrend(val arrow: String, val words: String, val change: Double?)

/** The pressure trend of a sensor with a barometer; a dash while there's under 3 hours of history. */
fun pressureTrend(d: Device): PressureTrend? {
    if ("pressure_hpa" !in d.readings) return null
    val change = d.trend["pressure_hpa"] ?: return PressureTrend("–", "trend after 3 hours of readings", null)
    val (arrow, words) = when {
        change > 3.6 -> "↑" to "rising quickly"
        change > 1.6 -> "↗" to "rising"
        change > 0.5 -> "↗" to "rising slowly"
        change >= -0.5 -> "→" to "steady"
        change >= -1.6 -> "↘" to "falling slowly"
        change >= -3.6 -> "↘" to "falling"
        else -> "↓" to "falling quickly"
    }
    return PressureTrend(arrow, words, change)
}

/** "27.81 inHg ↘" (or "27.81 inHg –" while there's no trend yet). */
fun pressureWithArrow(d: Device): String? {
    val p = d.readings["pressure_hpa"] ?: return null
    return "${formatReading("pressure_hpa", p)} ${pressureTrend(d)?.arrow ?: ""}".trim()
}

/** "Falling slowly: −0.04 inHg in 3 hours". (The trend's words go by the change in hPa, the usual
 *  barometer bands; only the number shown is converted.) */
fun pressureTrendText(t: PressureTrend): String =
    t.words.replaceFirstChar { it.uppercase() } +
        (t.change?.let { ": %s inHg in 3 hours".format("%+.2f".format(it * INHG_PER_HPA).replace('-', '−')) } ?: "")

// ----- Highs and lows over the last 24 hours (worked out by sensor-bridge)

/** The shown readings that have a 24-hour high and low, in display order (none for a door or camera). */
fun highsLows(d: Device): List<Pair<String, LowHigh>> =
    shownReadings(d.readings).mapNotNull { (key, _) -> d.range[key]?.let { key to it } }

/** A reading's icon, for the highs and lows. */
fun readingIcon(key: String): ImageVector = when (key) {
    "temp_f", "temp_c" -> Icons.Filled.Thermostat
    "humidity" -> Icons.Filled.WaterDrop
    "pressure_hpa" -> Icons.Filled.Speed
    "flow_lpm", "total_l" -> Icons.Filled.Water
    else -> Icons.Filled.Sensors
}

/** A value with a short unit only ("67.9°F", "44%", "27.82"): the icon says what it is. */
fun formatCompact(key: String, value: Double): String {
    val f = readingFormat(key)
    val number = "%.${f.decimals}f".format(value * f.scale)
    return if (f.unit == "%" || f.unit.startsWith("°")) number + f.unit else number
}

// ----- Temperature alerts (the Pi's thresholds are in °F)

/** "110°F", "32.5°F". */
fun degrees(f: Double): String = if (f % 1.0 == 0.0) "${f.toLong()}°F" else "%.1f°F".format(f)

/** The limits the Pi accepts for a threshold, as the Firestore rules do. */
val ALERT_LIMITS = -60.0..200.0

/** "Too hot" / "Too cold" while a sensor is beyond a threshold, else null. */
fun alertText(d: Device): String? = d.alert?.let { a ->
    when (a.state) {
        "high" -> "Too hot: above ${degrees(a.highF)}"
        "low" -> "Too cold: below ${degrees(a.lowF)}"
        else -> null
    }
}

/** A location's sensors at a glance, for its home-screen card, a line each: how many sensors are
 *  online ("2 sensors online") and how many aren't ("1 sensor offline": not reporting for whatever
 *  reason). (Its alerts are icons by its name: [placeAlerts].) */
fun placeLooks(devices: List<Device>): List<Look> {
    if (devices.isEmpty()) return listOf(Look("No sensors installed", UNKNOWN))
    val online = devices.count { it.status == "ok" }
    val offline = devices.size - online
    return listOfNotNull(
        Look("${sensors(online)} online", OK).takeIf { online > 0 },
        Look("${sensors(offline)} offline", BAD).takeIf { offline > 0 },
    )
}

/** A sensor beyond one of its alert thresholds: too hot ([hot]) or too cold, and its temperature. */
data class ActiveAlert(val hot: Boolean, val temp: String)

/** The location's sensors that are too hot or too cold right now. */
fun placeAlerts(devices: List<Device>): List<ActiveAlert> = devices.mapNotNull { d ->
    val state = d.alert?.state
    if (state != "high" && state != "low") return@mapNotNull null
    ActiveAlert(state == "high", d.readings["temp_f"]?.let { formatReading("temp_f", it) } ?: "")
}

private fun sensors(n: Int) = if (n == 1) "1 sensor" else "$n sensors"

fun isDoor(d: Device) = "open" in d.readings || d.type == "door"

fun isCamera(d: Device) = d.type == "cam" || d.type == "camera"

fun isRecording(d: Device) = (d.readings["recording"] ?: 0.0) >= 0.5

fun doorText(d: Device): String = when (val open = d.readings["open"]) {
    null -> "—"
    else -> if (open >= 0.5) "OPEN" else "CLOSED"
}

// ----- Time

private val zone: ZoneId get() = ZoneId.systemDefault()
val TIME: DateTimeFormatter = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM")

/** "10:42", "yesterday 10:42" or "Tue 8 Dec 10:42". */
fun clock(t: Instant?): String {
    if (t == null) return "—"
    val local = t.atZone(zone)
    val today = LocalDate.now(zone)
    return when (local.toLocalDate()) {
        today -> TIME.format(local)
        today.minusDays(1) -> "yesterday ${TIME.format(local)}"
        else -> "${DAY.format(local)} ${TIME.format(local)}"
    }
}

/** "just now", "5 min ago", "3 h ago", "2 d ago". */
fun ago(t: Instant?): String {
    if (t == null) return "—"
    val s = Duration.between(t, Instant.now()).seconds
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86400 -> "${s / 3600} h ago"
        else -> "${s / 86400} d ago"
    }
}

fun duration(seconds: Double): String {
    val s = seconds.toLong()
    return when {
        s < 3600 -> "${s / 60} min"
        s < 86400 -> "${s / 3600} h ${s % 3600 / 60} min"
        else -> "${s / 86400} d ${s % 86400 / 3600} h"
    }
}

// ----- Status

val OK = Color(0xFF2E7D32)
val WARN = Color(0xFFF9A825)
val BAD = Color(0xFFC62828)
val UNKNOWN = Color(0xFF9E9E9E)
val COLD = Color(0xFF1E88E5) // a too-cold alert (too hot is BAD's red)

data class Look(val text: String, val color: Color)

fun deviceLook(d: Device): Look = when (d.status) {
    "ok" -> Look("OK", OK)
    "stale" -> Look("No recent readings", WARN)
    "board_offline" -> Look("Offline", BAD)
    "sensor_error" -> Look("Sensor error", BAD)
    else -> Look("Unknown", UNKNOWN)
}
