package com.nhargrex.sensor.data

import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import java.time.Instant

// The documents sensor-bridge writes on the Pi, under sensors/<uid>/ (see sensor-bridge/README.md).

/** A sensor: sensors/<uid>/devices/<location>-<type>, e.g. garage-climate. */
data class Device(
    val id: String,
    val name: String, // friendly name, from the Pi's config
    val icon: String?, // Material icon name, from the Pi's config
    val location: String,
    val type: String, // climate, door, ...
    val board: String,
    val online: Boolean,
    val status: String, // ok, stale, board_offline, sensor_error
    val statusDetail: String,
    val statusSince: Instant?,
    val readings: Map<String, Double>,
    val readingTime: Instant?,
    val changed: Map<String, Instant?>, // event readings (a door's "open") -> when it last changed
    val rssi: Long?,
    val lastClip: LastClip?, // the camera's newest clip (written by the door service)
    val trend: Map<String, Double>, // reading -> change over the last 3 hours (absent for the first 3 hours)
    val range: Map<String, LowHigh>, // reading -> lowest and highest over the last 24 hours
    val alert: AlertInfo?, // a sensor with a temperature: its alert thresholds and state
)

/** A temperature sensor's alert, as the Pi reports it: the thresholds in force ([custom]: set in the
 *  app rather than the Pi's defaults) and whether it's "normal", "high" (too hot) or "low" (too cold). */
data class AlertInfo(val state: String, val since: Instant?, val lowF: Double, val highF: Double, val custom: Boolean)

/** A reading's lowest and highest over a period. */
data class LowHigh(val low: Double, val high: Double)

/** The newest camera clip. [request] is the app's record request it answers (null for a clip the
 *  door took); [error] says why a requested clip failed. */
data class LastClip(val name: String?, val time: Instant?, val request: Long?, val error: String?)

/** A location's friendly name and icon, from the Pi's config. */
data class Place(val id: String, val name: String, val icon: String?)

/** A sensor board (an ESP32, or the door service acting as the garage board). */
data class Board(val online: Boolean?, val since: Instant?, val lastSeen: Instant?, val info: Map<String, String>)

/** The Pi: sensors/<uid>/hubs/pi. */
data class Hub(
    val name: String,
    val state: String, // running, stopping
    val started: Instant?,
    val lastSeen: Instant?,
    val answered: Long?, // r_ts of the last refresh request the bridge answered
    val services: Map<String, String>, // systemd service -> active / inactive / ...
    val stats: Map<String, Double>, // cpu_temp_c, disk_free_gb, mem_used_mb, uptime_s
    val boards: Map<String, Board>,
    val places: Map<String, Place>,
)

/** Min, average and max of a reading over one hour. */
data class Stat(val min: Double, val avg: Double, val max: Double)

/** One hour of a sensor's history: devices/<id>/hourly/<yyyyMMddHH, UTC>. */
data class HourSummary(val start: Instant, val samples: Long, val stats: Map<String, Stat>)

/** A camera clip in Storage: videos/<uid>/security-yyyyMMdd-HHmmss.mp4. */
data class Clip(val name: String, val time: Instant?)

/** Who an owner's sensors are shared with: sensorsAccess/<owner uid>. [name] is what the people
 *  they're shared with see; [notify] are the viewers who get the site's alerts. Emails in lower case. */
/** [admins]: the viewers who may also reboot and shut down the owner's hub. */
data class Sharing(
    val owner: String,
    val name: String,
    val viewers: List<String>,
    val notify: List<String>,
    val admins: List<String> = emptyList(),
)

private fun Any?.asInstant(): Instant? = (this as? Timestamp)?.toDate()?.toInstant()

private fun Any?.asDouble(): Double? = (this as? Number)?.toDouble()

private fun Any?.asMap(): Map<String, Any?> =
    (this as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v } ?: emptyMap()

private fun Map<String, Any?>.numbers(): Map<String, Double> =
    mapNotNull { (k, v) -> v.asDouble()?.let { k to it } }.toMap()

fun DocumentSnapshot.toDevice(): Device? {
    if (!exists()) return null
    return Device(
        id = id,
        name = getString("name") ?: id,
        icon = getString("icon"),
        location = getString("location") ?: "",
        type = getString("type") ?: "",
        board = getString("board") ?: "",
        online = getBoolean("online") ?: false,
        status = getString("status") ?: "unknown",
        statusDetail = getString("status_detail") ?: "",
        statusSince = get("status_since").asInstant(),
        readings = get("readings").asMap().numbers(),
        readingTime = get("reading_time").asInstant(),
        changed = get("changed").asMap().mapValues { (_, v) -> v.asInstant() },
        rssi = get("rssi").asDouble()?.toLong(),
        lastClip = get("last_clip").asMap().takeIf { it.isNotEmpty() }?.let { c ->
            LastClip(c["name"] as? String, c["time"].asInstant(), c["request"].asDouble()?.toLong(), c["error"] as? String)
        },
        trend = get("trend").asMap().numbers(),
        range = get("range").asMap().mapNotNull { (k, v) ->
            val m = v.asMap()
            val low = m["min"].asDouble()
            val high = m["max"].asDouble()
            if (low != null && high != null) k to LowHigh(low, high) else null
        }.toMap(),
        alert = get("alert").asMap().let { a ->
            val low = a["low_f"].asDouble()
            val high = a["high_f"].asDouble()
            if (low == null || high == null) null
            else AlertInfo(a["state"] as? String ?: "normal", a["since"].asInstant(), low, high, a["custom"] == true)
        },
    )
}

fun DocumentSnapshot.toHub(): Hub? {
    if (!exists()) return null
    return Hub(
        name = getString("name") ?: id,
        state = getString("state") ?: "",
        started = get("started").asInstant(),
        lastSeen = get("last_seen").asInstant(),
        answered = get("answered").asDouble()?.toLong(),
        services = get("services").asMap().mapValues { (_, v) -> v?.toString() ?: "" },
        stats = get("stats").asMap().numbers(),
        boards = get("boards").asMap().mapValues { (_, v) ->
            val b = v.asMap()
            Board(
                online = b["online"] as? Boolean,
                since = b["since"].asInstant(),
                lastSeen = b["last_seen"].asInstant(),
                info = b["info"].asMap().mapValues { (_, x) -> x?.toString() ?: "" },
            )
        },
        places = get("locations").asMap().mapValues { (id, v) ->
            val p = v.asMap()
            Place(id, p["name"] as? String ?: defaultName(id), p["icon"] as? String)
        },
    )
}

fun DocumentSnapshot.toHourSummary(): HourSummary? {
    val start = get("start").asInstant() ?: return null
    val stats = get("stats").asMap().mapNotNull { (key, v) ->
        val s = v.asMap()
        val min = s["min"].asDouble()
        val avg = s["avg"].asDouble()
        val max = s["max"].asDouble()
        if (min != null && avg != null && max != null) key to Stat(min, avg, max) else null
    }.toMap()
    return HourSummary(start, get("samples").asDouble()?.toLong() ?: 0, stats)
}

fun DocumentSnapshot.toSharing(): Sharing? {
    if (!exists()) return null
    fun strings(field: String) = (get(field) as? List<*>)?.filterIsInstance<String>() ?: emptyList()
    return Sharing(id, getString("name") ?: "", strings("viewers"), strings("notify"), strings("admins"))
}

/** "basement-sump" -> "Basement sump", as the bridge does when the config has no name. */
fun defaultName(id: String): String = id.replace('-', ' ').replaceFirstChar { it.uppercase() }
