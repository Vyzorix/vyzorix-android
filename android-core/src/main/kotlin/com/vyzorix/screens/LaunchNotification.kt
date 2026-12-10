package com.vyzorix.screens

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * The tier-1 launch: a notification whose content intent is the app's launch intent.
 *
 * A headless agent cannot start an activity from the background (Android 10+ drops
 * it), and the package installer already proved this on a real device. A
 * notification the user taps is user-initiated and always allowed, so it is the
 * only route the OS offers — not a workaround.
 */
object LaunchNotification {
    private const val CHANNEL_ID = "vyzorix_launch"
    private const val CHANNEL_NAME = "App launches"

    @SuppressLint("MissingPermission") // guarded by areNotificationsEnabled() below.
    fun post(
        context: Context,
        intent: Intent,
        packageName: String,
        label: String,
    ): Int {
        ensureChannel(context)

        val id = ("launch:" + packageName).hashCode() and 0x7FFFFFFF
        val pending =
            PendingIntent.getActivity(
                context,
                id,
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Open ${label.ifBlank { packageName }}")
                .setContentText("Tap to open $packageName on the device")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()

        // Covers both the POST_NOTIFICATIONS grant (Android 13+) and a blocked channel.
        val manager = NotificationManagerCompat.from(context)
        if (manager.areNotificationsEnabled()) {
            manager.notify(id, notification)
        }

        return id
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT),
        )
    }
}
