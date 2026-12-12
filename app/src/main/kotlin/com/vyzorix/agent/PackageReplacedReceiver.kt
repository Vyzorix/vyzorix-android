package com.vyzorix.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * After an update, the package installer resets component state and some OEMs drop
 * the accessibility grant.
 *
 * The real fix is the shared accessibility component name (the mini and the full
 * agent both use `com.vyzorix.agent.VyzorixAccessibilityService`), so the grant
 * normally survives the update. This receiver is the fallback for an OEM that
 * still drops it: restore the launcher icon and post a notification that opens
 * Accessibility settings, with an App-info action for the "Allow restricted
 * settings" step.
 *
 * There is no API that makes the OS post that option; the notification is the
 * guidance the app is allowed to give.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        LauncherIcon.setHidden(context, hidden = false)
        if (LauncherIcon.isArmed(context)) return

        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return

        ensureChannel(context)

        val accessibility =
            PendingIntent.getActivity(
                context,
                ACCESSIBILITY_REQUEST_CODE,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val appInfo =
            PendingIntent.getActivity(
                context,
                APP_INFO_REQUEST_CODE,
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val text =
            "Re-enable accessibility so the agent can start. If the switch is " +
                "restricted, open App info → ⋮ → Allow restricted settings first."

        val notification =
            NotificationCompat.Builder(context, CHANNEL)
                .setContentTitle("Vyzorix updated")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(accessibility)
                .addAction(0, "Open accessibility", accessibility)
                .addAction(0, "App info", appInfo)
                .setAutoCancel(true)
                .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Vyzorix updates", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private companion object {
        const val CHANNEL = "vyzorix-update"
        const val NOTIFICATION_ID = 4
        const val ACCESSIBILITY_REQUEST_CODE = 4
        const val APP_INFO_REQUEST_CODE = 5
    }
}
