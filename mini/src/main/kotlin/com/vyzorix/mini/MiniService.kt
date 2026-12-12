package com.vyzorix.mini

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vyzorix.service.CloudLinkProvider

/** Holds the cloud connection in one foreground service. Headless otherwise. */
class MiniService : Service() {
    override fun onCreate() {
        super.onCreate()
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        runCatching { CloudLinkProvider.get()?.stop() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL, "Vyzorix", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL)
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

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MiniService::class.java))
        }
    }
}
