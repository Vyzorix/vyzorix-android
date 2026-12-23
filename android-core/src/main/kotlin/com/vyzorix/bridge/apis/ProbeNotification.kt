package com.vyzorix.bridge.apis

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * The one tap that enables the probe.
 *
 * Android refuses to start any component of a package that has never been launched, and
 * that includes the agent binding the probe's headless service — `stopped=true` is
 * enforced by the package manager, not by us. A notification whose content intent is the
 * probe's own no-display activity is the way out: the tap is user-initiated, so the
 * system starts the probe, the stopped flag clears, and from then on the agent drives it
 * headlessly with no further interaction.
 *
 * It is posted by the agent, not by the probe, because a stopped app cannot post anything.
 */
internal object ProbeNotification {
    private const val CHANNEL_ID = "vyzorix_probe"
    private const val CHANNEL_NAME = "Device diagnostics"
    private const val REQUEST = 41

    /** The probe's no-display activity: it exists only to clear the stopped state. */
    const val PROVISION_COMPONENT = "com.vyzorix.launchdiag/.ProvisionActivity"

    @SuppressLint("MissingPermission") // guarded by areNotificationsEnabled().
    fun post(context: Context): Int? {
        val target = ComponentName.unflattenFromString(PROVISION_COMPONENT) ?: return null

        ensureChannel(context)

        val open =
            PendingIntent.getActivity(
                context,
                REQUEST,
                Intent()
                    .setComponent(target)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val notification =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Enable device diagnostics")
                .setContentText("Tap once to let the agent collect this device's diagnostics.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build()

        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return null

        manager.notify(REQUEST, notification)

        return REQUEST
    }

    fun cancel(context: Context) {
        NotificationManagerCompat.from(context).cancel(REQUEST)
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH),
        )
    }
}
