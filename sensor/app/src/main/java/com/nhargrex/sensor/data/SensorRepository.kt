package com.nhargrex.sensor.data

import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.firebase.Firebase
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.firestore
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Reads what the Pi writes to Firestore and Storage, and sends it requests. */
class SensorRepository {
    private val db = Firebase.firestore
    private val storage = FirebaseStorage.getInstance()

    private fun sensors(uid: String) = db.collection("sensors").document(uid)

    /** All sensors, live. */
    fun devices(uid: String): Flow<List<Device>> = callbackFlow {
        val registration = sensors(uid).collection("devices").addSnapshotListener { snapshot, error ->
            if (error != null) Log.w(TAG, "devices: $error")
            if (snapshot != null) trySend(snapshot.documents.mapNotNull { it.toDevice() })
        }
        awaitClose { registration.remove() }
    }

    /** The Pi's document, live. */
    fun hub(uid: String): Flow<Hub?> = callbackFlow {
        val registration = sensors(uid).collection("hubs").document(HUB_ID).addSnapshotListener { snapshot, error ->
            if (error != null) Log.w(TAG, "hub: $error")
            if (snapshot != null) trySend(snapshot.toHub())
        }
        awaitClose { registration.remove() }
    }

    /** The last [hours] hourly summaries of a sensor, oldest first. */
    suspend fun hourly(uid: String, deviceId: String, hours: Int): List<HourSummary> =
        sensors(uid).collection("devices").document(deviceId).collection("hourly")
            .orderBy("start", Query.Direction.DESCENDING)
            .limit(hours.toLong())
            .get().await()
            .documents.mapNotNull { it.toHourSummary() }
            .reversed()

    /** Asks the Pi to report (r_cmd 1, as the app always has); returns the request's r_ts, which the
     *  bridge copies to hubs/pi.answered when it answers. */
    suspend fun requestRefresh(uid: String): Long = request(uid, 1)

    /** Asks the door service to record a clip (r_cmd 2); returns the request's r_ts, which it
     *  copies to the camera's last_clip.request once the clip is uploaded. */
    suspend fun requestRecording(uid: String): Long = request(uid, 2)

    /** Asks the door service to reboot the Pi (r_cmd 3). */
    suspend fun requestReboot(uid: String) {
        request(uid, 3)
    }

    private suspend fun request(uid: String, cmd: Int): Long {
        val rTs = System.currentTimeMillis() / 1000
        db.collection("sensorsRefreshRequest").document(uid)
            .set(mapOf("r_ts" to rTs, "r_cmd" to cmd)).await()
        return rTs
    }

    /** Saves this phone's FCM token to fcmTokens/<uid>, where the Pi looks for it to send
     *  notifications. Done each time the app starts, as tokens change on reinstall. */
    suspend fun saveFcmToken(uid: String) {
        storeFcmToken(uid, FirebaseMessaging.getInstance().token.await()).await()
    }

    fun storeFcmToken(uid: String, token: String): Task<Void> =
        db.collection("fcmTokens").document(uid)
            .set(mapOf("token" to token, "timestamp" to FieldValue.serverTimestamp()))

    /** The latest camera clips, newest first. */
    suspend fun clips(uid: String, max: Int = 10): List<Clip> =
        storage.getReference("videos/$uid").listAll().await().items
            .map { it.name }
            .filter { it.startsWith("security-") && it.endsWith(".mp4") }
            .sortedDescending()
            .take(max)
            .map { Clip(it, clipTime(it)) }

    suspend fun clipUrl(uid: String, name: String): String =
        storage.getReference("videos/$uid/$name").downloadUrl.await().toString()

    /** security-20251130-175019.mp4 -> its time (the Pi names clips in its local time). */
    private fun clipTime(name: String): Instant? = try {
        LocalDateTime.parse(name.removePrefix("security-").removeSuffix(".mp4"), CLIP_NAME)
            .atZone(ZoneId.systemDefault()).toInstant()
    } catch (e: Exception) {
        null
    }

    companion object {
        const val HUB_ID = "pi"
        private const val TAG = "SensorRepository"
        private val CLIP_NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
