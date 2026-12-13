package com.rokid.context.phone.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * s82 (12 Dec 2026): a phone pause that was never resumed on the phone makes every automatic restart of the glasses link refuse (`auto_start trigger ... reason=phone_paused`); the owner lost
 * about 30 minutes of the scooty hour to it without knowing. One quiet notification says so and opens the app, where Resume lives. No content, no names. No notification permission = nothing,
 * silently. The caller's denial line is already limited to one per minute; the fixed id keeps it one notification.
 */
class PhonePausedNotifier(private val context: Context) {
    fun blocked() {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Glasses cannot reconnect", NotificationManager.IMPORTANCE_LOW))
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val text = "Capture is paused on your phone, so the glasses cannot reconnect by themselves. Tap to open PCA and resume."
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Capture is paused")
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true).setAutoCancel(true).setContentIntent(open)
            .setTimeoutAfter(TIMEOUT_MS) // a pause that ends without the hub starting again must not leave this standing; a fresh denial posts it again
            .build()
        try { nm.notify(NOTIFICATION_ID, n) } catch (_: SecurityException) { }
    }

    /** The pause ended or the hub is running again. */
    fun cleared() { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }

    companion object { const val CHANNEL = "glasses_reconnect_blocked"; const val NOTIFICATION_ID = 4121; const val TIMEOUT_MS = 15L * 60_000 }
}
