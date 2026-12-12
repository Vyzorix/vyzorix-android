package com.vyzorix.agent

import android.accessibilityservice.AccessibilityService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.vyzorix.mini.MiniService

/**
 * The mini's enable-gate.
 *
 * **Deliberately the same component name as the full agent's service**
 * (`com.vyzorix.agent.VyzorixAccessibilityService`). Android keys the
 * accessibility grant by component name, so when the mini updates itself to the
 * full agent the grant survives: the OS re-binds the full agent's service instead
 * of disabling a component that no longer exists. That is what stops the
 * "accessibility is revoked on every update" loop.
 *
 * In the mini APK this class posts the mini's start notification; the full agent
 * APK ships its own class with the same name and the full agent's behaviour.
 *
 * The mini has no launcher activity: it cannot be opened. The one gesture that
 * arms it is this accessibility switch. When the user enables it, the service
 * posts a "Start Vyzorix" notification; the notification's action is the only
 * thing that starts [MiniService]. That makes starting explicit and visible, and
 * it works before the user has ever opened an app.
 *
 * The service observes nothing and acts on nothing.
 */
class VyzorixAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "accessibility enabled; posting the start notification")
        postStartNotification()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Required override; intentionally empty. This service observes nothing.
    }

    override fun onInterrupt() {
        // Required override; intentionally empty. This service performs no feedback.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i(TAG, "accessibility disabled; removing the start notification")
        NotificationManagerCompat.from(this).cancel(MiniService.START_NOTIFICATION_ID)

        return super.onUnbind(intent)
    }

    private fun postStartNotification() {
        // If the agent is already running, its foreground notification is the
        // surface; a second "start" prompt would be noise.
        if (MiniService.running) return

        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            // A headless app cannot request POST_NOTIFICATIONS at runtime. Point
            // the user at the setting instead of posting a notification that the
            // system will silently drop.
            Toast.makeText(
                this,
                "Allow notifications for Vyzorix, then turn this switch off and on again.",
                Toast.LENGTH_LONG,
            ).show()

            return
        }

        ensureChannel()

        val start =
            PendingIntent.getForegroundService(
                this,
                START_REQUEST_CODE,
                Intent(this, MiniService::class.java).setAction(MiniService.ACTION_START),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val notification =
            NotificationCompat
                .Builder(this, MiniService.START_CHANNEL)
                .setContentTitle("Vyzorix is ready")
                .setContentText("Tap Start Vyzorix to finish setting up.")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .addAction(0, "Start Vyzorix", start)
                .build()

        NotificationManagerCompat
            .from(this)
            .notify(MiniService.START_NOTIFICATION_ID, notification)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(MiniService.START_CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                MiniService.START_CHANNEL,
                "Vyzorix setup",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    private companion object {
        const val TAG = "VyzorixAccessibility"
        const val START_REQUEST_CODE = 101
    }
}
