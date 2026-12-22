package com.vyzorix.bridge.apis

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
 * The one-tap prompt: a notification the user acts on, so the agent can ask a question
 * on a headless device.
 *
 * A background activity start is dropped, so a dialog the agent opens itself may never
 * appear; a notification is user-initiated and always allowed. This is the shared
 * primitive behind the install confirmation and every other "may I?" the agent needs to
 * ask, so the channel, the ongoing flag and the per-prompt id live in one place.
 */
internal object PromptNotifier {
    const val CHANNEL_ID = "vyzorix_prompt"
    private const val CHANNEL_NAME = "Prompts"

    data class Choice(
        val id: String,
        val label: String,
    )

    /** Choices answered through [PromptReceiver], for the generic question. */
    @SuppressLint("MissingPermission") // guarded by areNotificationsEnabled().
    fun post(
        context: Context,
        promptId: String,
        title: String,
        text: String,
        choices: List<Choice>,
        ongoing: Boolean = true,
    ): Int =
        postActions(
            context = context,
            promptId = promptId,
            title = title,
            text = text,
            ongoing = ongoing,
            actions =
                choices.map { choice ->
                    choice.label to
                        PendingIntent.getBroadcast(
                            context,
                            requestCode(promptId, choice.id),
                            Intent(context, PromptReceiver::class.java)
                                .putExtra(PromptReceiver.EXTRA_PROMPT, promptId)
                                .putExtra(PromptReceiver.EXTRA_CHOICE, choice.id),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                },
        )

    /**
     * The renderer both prompt shapes share: a caller that brings its own
     * `PendingIntent`s (the install confirmation, whose actions are not a simple
     * question) gets the same channel, id and ongoing behaviour as the generic prompt.
     */
    @SuppressLint("MissingPermission") // guarded by areNotificationsEnabled().
    fun postActions(
        context: Context,
        promptId: String,
        title: String,
        text: String,
        actions: List<Pair<String, PendingIntent>>,
        ongoing: Boolean = true,
    ): Int {
        ensureChannel(context)

        val id = idOf(promptId)
        val builder =
            NotificationCompat
                .Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setAutoCancel(!ongoing)

        for ((label, intent) in actions) {
            builder.addAction(0, label, intent)
        }

        val manager = NotificationManagerCompat.from(context)
        if (manager.areNotificationsEnabled()) {
            manager.notify(id, builder.build())
        }

        return id
    }

    fun cancel(
        context: Context,
        promptId: String,
    ) {
        NotificationManagerCompat.from(context).cancel(idOf(promptId))
    }

    private fun idOf(promptId: String): Int =
        ("prompt:" + promptId).hashCode() and BridgeLimits.INT_MAX

    /**
     * The request code for one choice of one prompt.
     *
     * Derived from the prompt id as well as the choice: `idOf(promptId) + choice.hashCode()`
     * could collide across two live prompts, and `FLAG_UPDATE_CURRENT` would then rewrite
     * one prompt's extras with the other's, so a tap on the wrong notification would
     * answer the wrong question.
     */
    private fun requestCode(
        promptId: String,
        choiceId: String,
    ): Int = ("prompt:" + promptId + ":" + choiceId).hashCode() and BridgeLimits.INT_MAX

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
