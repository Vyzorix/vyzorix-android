package com.vyzorix.bridge.apis

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * The confirmation prompt for an install that needs the user.
 *
 * When a session reports `STATUS_PENDING_USER_ACTION`, the platform expects the app
 * to show its dialog. An agent that is headless cannot: starting an activity from a
 * background receiver is dropped from Android 10 on. A notification the user taps is
 * user-initiated and always allowed, so it is the route the OS offers rather than a
 * workaround — the same conclusion [com.vyzorix.screens.LaunchNotification] records
 * for launches.
 *
 * The notification is ongoing on purpose: the session stays open until the dialog is
 * answered, so a prompt that could be swiped away would leave an install half-done
 * with nothing on screen to finish it. Accept opens the platform's dialog; Decline
 * abandons the session, which is the only way to release it.
 */
internal object InstallNotification {
    @SuppressLint("MissingPermission") // guarded by areNotificationsEnabled().
    fun post(
        context: Context,
        sessionId: Int,
        packageName: String,
        label: String,
        confirm: Intent,
    ): Int {
        val id = sessionId
        val dialog =
            PendingIntent.getActivity(
                context,
                id,
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val decline =
            PendingIntent.getBroadcast(
                context,
                id,
                Intent(context, InstallResultReceiver::class.java)
                    .setAction(InstallResultReceiver.ACTION_DECLINE)
                    .putExtra(InstallResultReceiver.EXTRA_SESSION, sessionId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        // The prompt rendering (channel, id, ongoing) lives in PromptNotifier; this API
        // only supplies the two actions, because decline has to abandon a session rather
        // than answer a question.
        return PromptNotifier.postActions(
            context = context,
            promptId = "install-$sessionId",
            title = "Install ${label.ifBlank { packageName }}",
            text = "Tap to confirm installing $packageName",
            ongoing = true,
            actions = listOf("Install" to dialog, "Decline" to decline),
        )
    }

    fun cancel(
        context: Context,
        sessionId: Int,
    ) {
        PromptNotifier.cancel(context, "install-$sessionId")
    }
}
