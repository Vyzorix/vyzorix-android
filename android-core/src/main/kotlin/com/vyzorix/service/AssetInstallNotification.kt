package com.vyzorix.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.vyzorix.R

/**
 * The notification for one console-driven asset install, through every stage.
 *
 * It is separate from [DeviceNotification] for the same reason the OTA prompt is: an
 * install has its own lifecycle and must not replace the persistent status
 * notification. It also has its own id and channel, so a bar the user is watching is
 * not silenced by the status channel's low importance.
 *
 * The download bar is determinate when the size is known ([percent] >= 0) and
 * indeterminate when it is not, so it never shows a percentage it cannot back up. A
 * failed or paused install keeps the staged bytes, so it offers **Resume** — the same
 * durable retry the OTA prompt gives. While bytes are moving it offers **Pause**.
 */
class AssetInstallNotification(
    private val context: Context,
) {
    /**
     * Renders [stage] for [name] of [kind].
     *
     * [detail] is the failure reason, or what is being extracted; it is shown verbatim
     * so "what happened" is the device's own words rather than a generic message.
     */
    fun show(
        kind: String,
        name: String,
        stage: AssetInstallStage,
        percent: Int,
        detail: String,
    ) {
        ensureChannel()

        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }

        builder
            .setSmallIcon(R.drawable.vyzorix_notification_icon)
            .setColor(DeviceNotification.BURGUNDY)
            .setContentTitle(title(kind, stage))
            .setContentText(text(name, stage, percent, detail))
            .setStyle(Notification.BigTextStyle().bigText(bigText(name, stage, detail)))
            .setOnlyAlertOnce(true)
            .setOngoing(
                !stage.resumable &&
                    stage != AssetInstallStage.READY &&
                    stage != AssetInstallStage.SKIPPED,
            )

        when (stage) {
            AssetInstallStage.DOWNLOADING ->
                builder.setProgress(PROGRESS_MAX, if (percent >= 0) percent else 0, percent < 0)

            AssetInstallStage.QUEUED,
            AssetInstallStage.CHECKING,
            AssetInstallStage.VERIFYING,
            AssetInstallStage.EXTRACTING,
            -> builder.setProgress(PROGRESS_MAX, 0, true)

            else -> builder.setProgress(0, 0, false)
        }

        when {
            stage.resumable ->
                builder.addAction(
                    action(
                        "Resume",
                        VyzorixForegroundService.ACTION_RESUME_ASSET,
                        RESUME_REQUEST_CODE,
                    ),
                )

            stage == AssetInstallStage.QUEUED ||
                stage == AssetInstallStage.CHECKING ||
                stage == AssetInstallStage.DOWNLOADING ||
                stage == AssetInstallStage.VERIFYING ||
                stage == AssetInstallStage.EXTRACTING ->
                builder.addAction(
                    action(
                        "Pause",
                        VyzorixForegroundService.ACTION_PAUSE_ASSET,
                        PAUSE_REQUEST_CODE,
                    ),
                )
        }

        runCatching {
            notificationManager()?.notify(NOTIFICATION_ID, builder.build())
        }
    }

    /** Removes the notification (a finished install, or a dismissal). */
    fun clear() {
        runCatching {
            notificationManager()?.cancel(NOTIFICATION_ID)
        }
    }

    private fun title(
        kind: String,
        stage: AssetInstallStage,
    ): String =
        when (stage) {
            AssetInstallStage.READY -> "Vyzorix — installed"
            AssetInstallStage.SKIPPED -> "Vyzorix — already installed"
            AssetInstallStage.FAILED -> "Vyzorix — install failed"
            AssetInstallStage.PAUSED -> "Vyzorix — install paused"
            else -> "Vyzorix — installing ${kind.ifBlank { "asset" }}"
        }

    private fun text(
        name: String,
        stage: AssetInstallStage,
        percent: Int,
        detail: String,
    ): String =
        when (stage) {
            AssetInstallStage.QUEUED -> "Queued: $name"
            AssetInstallStage.CHECKING -> "Checking what this device already has…"
            AssetInstallStage.DOWNLOADING ->
                if (percent >= 0) "Downloading $name — $percent%" else "Downloading $name…"
            AssetInstallStage.VERIFYING -> "Verifying $name…"
            AssetInstallStage.EXTRACTING -> "Extracting $name…"
            AssetInstallStage.READY -> "Installed $name"
            AssetInstallStage.SKIPPED -> detail.ifBlank { "Already installed: $name" }
            AssetInstallStage.FAILED -> "Failed: ${detail.ifBlank { "unknown error" }}"
            AssetInstallStage.PAUSED -> "Paused: ${detail.ifBlank { "tap Resume to continue" }}"
        }

    private fun bigText(
        name: String,
        stage: AssetInstallStage,
        detail: String,
    ): String =
        when (stage) {
            AssetInstallStage.READY ->
                "$name is installed. The container will use it on its next start."
            AssetInstallStage.SKIPPED -> detail.ifBlank { "Already installed: $name" }
            AssetInstallStage.FAILED ->
                "${detail.ifBlank { "The install failed." }}\n\n" +
                    "Tap Resume to try again; the downloaded bytes are kept."
            AssetInstallStage.PAUSED ->
                "${detail.ifBlank { "The install is paused." }}\n\n" +
                    "Tap Resume to continue from where it stopped."
            else -> "Installing $name…"
        }

    /** The Resume/Pause action: a foreground-service start, never an activity. */
    private fun action(
        title: String,
        action: String,
        requestCode: Int,
    ): Notification.Action {
        val intent = Intent(context, VyzorixForegroundService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pending =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, requestCode, intent, flags)
            } else {
                PendingIntent.getService(context, requestCode, intent, flags)
            }

        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Notification.Action.Builder(null, title, pending)
            } else {
                @Suppress("DEPRECATION")
                Notification.Action.Builder(0, title, pending)
            }

        return builder.build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager = notificationManager() ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Vyzorix assets",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    private fun notificationManager(): NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    companion object {
        /** Its own id, so a pushed asset does not replace the status or OTA prompt. */
        const val NOTIFICATION_ID = 4

        const val CHANNEL_ID = "vyzorix-assets"

        private const val RESUME_REQUEST_CODE = 3
        private const val PAUSE_REQUEST_CODE = 4
        private const val PROGRESS_MAX = 100
    }
}
