package com.vyzorix.bridge.apis

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Records which choice the user made on a [PromptNotifier] prompt, and hands it to the
 * call that is waiting for it.
 *
 * The wait is bounded and lives in memory: if the process dies while a prompt is on
 * screen, the answer is lost with it, which is the honest outcome — a durable answer
 * would need the prompt to be durable too.
 */
class PromptReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val promptId = intent.getStringExtra(EXTRA_PROMPT) ?: return
        val choice = intent.getStringExtra(EXTRA_CHOICE) ?: return

        PromptStore.complete(promptId, choice)
        PromptNotifier.cancel(context, promptId)
    }

    companion object {
        const val EXTRA_PROMPT = "com.vyzorix.prompt.id"
        const val EXTRA_CHOICE = "com.vyzorix.prompt.choice"
    }
}

/** The pending prompts, keyed by prompt id. */
internal object PromptStore {
    private val pending = ConcurrentHashMap<String, CompletableFuture<String>>()

    /** Completed outcomes, bounded, so `action=status` can report a late one. */
    private val results = ConcurrentHashMap<String, String>()
    private val order = java.util.concurrent.ConcurrentLinkedQueue<String>()

    fun register(promptId: String): CompletableFuture<String> =
        pending.computeIfAbsent(promptId) { CompletableFuture() }

    /**
     * Records the user's answer and wakes the waiter.
     *
     * The first outcome wins. A second broadcast for the same prompt (a double tap, or a
     * cancel racing the answer) must not overwrite what the person actually chose.
     */
    fun complete(
        promptId: String,
        choice: String,
    ) {
        pending.remove(promptId)?.complete(choice)
        remember(promptId, choice)
    }

    /**
     * Records an outcome that is not an answer — a timeout, or a cancel — so `status`
     * can name it instead of reporting `unknown` for a prompt that plainly existed.
     */
    fun expire(
        promptId: String,
        outcome: String,
    ) {
        pending.remove(promptId)?.complete(outcome)
        remember(promptId, outcome)
    }

    /** The recorded outcome, or null when the prompt is still pending or unknown. */
    fun result(promptId: String): String? = results[promptId]

    fun isPending(promptId: String): Boolean = pending.containsKey(promptId)

    private fun remember(
        promptId: String,
        outcome: String,
    ) {
        if (results.putIfAbsent(promptId, outcome) != null) return

        order.add(promptId)
        while (order.size > MAX_RESULTS) order.poll()?.let { results.remove(it) }
    }

    private const val MAX_RESULTS = 32

    /** The chosen id, or null on timeout. */
    fun await(
        promptId: String,
        timeoutMs: Long,
    ): String? =
        runCatching { register(promptId).get(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrNull()
            .also { pending.remove(promptId) }
}
