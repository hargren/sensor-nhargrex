package com.nhargrex.sensor

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** The app's notification channel and showing a notification from the Pi (door, low temperature). */
object Notifications {
    /** Also the manifest's default channel, which Android uses for the Pi's messages when the app
     *  is in the background. */
    const val CHANNEL = "alerts"

    fun createChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL, "Door and sensor alerts", NotificationManager.IMPORTANCE_HIGH)
        channel.description = "The garage door opening and closing, low temperatures"
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    fun allowed(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Shows a notification that opens the app when tapped (if notifications are allowed). */
    @SuppressLint("MissingPermission") // checked by allowed()
    fun show(context: Context, title: String, body: String) {
        if (!allowed(context)) return
        createChannel(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        NotificationManagerCompat.from(context).notify(System.currentTimeMillis().toInt(), notification)
    }
}
