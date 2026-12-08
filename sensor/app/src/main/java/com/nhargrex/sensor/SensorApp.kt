package com.nhargrex.sensor

import android.app.Application

/** The app's Application class (named in the manifest). Sensor history now comes from Firestore
 *  (the Pi's hourly summaries), so there is no local database any more. */
class SensorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Before any message arrives: Android puts the Pi's notifications on this channel.
        Notifications.createChannel(this)
    }
}
