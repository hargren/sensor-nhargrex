package com.nhargrex.sensor

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.nhargrex.sensor.data.SensorRepository

/** Receives the Pi's notifications (sent to the token in fcmTokens/<uid>) and new FCM tokens. */
class FCMService : FirebaseMessagingService() {

    /** Called while the app is in the foreground. (In the background Android shows the Pi's
     *  notification messages itself, on the alerts channel set in the manifest.) */
    override fun onMessageReceived(message: RemoteMessage) {
        val notification = message.notification ?: return
        Notifications.show(this, notification.title ?: getString(R.string.app_name), notification.body ?: "")
    }

    /** The token changes when the app is reinstalled or its data is cleared; the Pi needs the new one. */
    override fun onNewToken(token: String) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return // saved at sign-in instead
        SensorRepository().storeFcmToken(uid, token)
            .addOnFailureListener { Log.w("FCMService", "couldn't save the new token: $it") }
    }
}
