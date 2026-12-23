package com.vyzorix.mini

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.vyzorix.service.CloudLinkProvider

/** Holds the cloud connection in one foreground service. Headless otherwise. */
class MiniService : Service() {
    override fun onCreate() {
        super.onCreate()
        running = true

        // The gate's prompt has done its job; the foreground notification is now
        // the agent's surface.
        NotificationManagerCompat.from(this).cancel(START_NOTIFICATION_ID)

        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        // getOrCreate() builds the HTTP client and the Keystore key, and start()
        // enrolls. Both are network/keystore work that must not run on the main
        // thread: on a slow device it overran the service-start window and ANR'd
        // before the foreground notification was posted.
        Thread {
            runCatching { CloudLinkProvider.getOrCreate()?.start() }
                .onFailure { Log.e(TAG, "cloud link start failed", it) }
        }.apply { name = "mini-cloud-start" }.start()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_STICKY

    override fun onDestroy() {
        running = false
        runCatching { CloudLinkProvider.get()?.stop() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                NotificationChannel(
                    CHANNEL,
                    "Vyzorix",
                    NotificationManager.IMPORTANCE_LOW,
                )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat
            .Builder(this, CHANNEL)
            .setContentTitle("Vyzorix")
            .setContentText("Running in the background")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()

    companion object {
        private const val TAG = "MiniService"
        private const val CHANNEL = "vyzorix.mini"

        // Not 1: DeviceNotification owns id 1 (the pairing-code / state notification).
        // Sharing the id across two channels made the system keep two records for the
        // same key, so the foreground one and the pairing one could replace each other.
        private const val NOTIFICATION_ID = 100

        /** Set by the accessibility gate's notification action. */
        const val ACTION_START = "com.vyzorix.mini.action.START"

        /** The gate's "Start Vyzorix" prompt, owned by [MiniAccessibilityService]. */
        const val START_CHANNEL = "vyzorix.mini.start"
        const val START_NOTIFICATION_ID = 101

        /** True while this service holds the cloud link; the gate uses it to avoid
         *  re-prompting an already-running agent. Same process, so a plain flag is
         *  enough. */
        @Volatile
        var running = false
            private set
    }
}
