package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Asks the person holding the device one question, and collects the answer.
 *
 * `action=ask` posts an ongoing notification with the caller's choices. `waitMs` decides
 * the shape: a positive value blocks for the answer (the common case), and `0` returns
 * immediately with the prompt id — the fire-and-forget form a console uses when it would
 * rather poll than hold a request open. `action=status` then reports the answer, and
 * `action=cancel` withdraws the prompt.
 *
 * `timeout` is a result, not a failure: "nobody was there" is information.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object UserPromptApi : ApiHandler {
    const val NAME = "user_prompt"

    private val ACTIONS = listOf("ask", "status", "cancel")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "ask")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        if (action == "status") return status(call)
        if (action == "cancel") return cancel(call)

        val title = Args.text(call, "title")
        if (title.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "title is required")
        }

        val choices =
            Args.csv(call, "choices").map { entry ->
                PromptNotifier.Choice(
                    id = entry.substringBefore('=').trim(),
                    label = entry.substringAfter('=', entry).trim(),
                )
            }

        if (choices.size !in 1..MAX_CHOICES) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "choices must be 1 to $MAX_CHOICES entries, as id or id=Label",
            )
        }
        // An empty or repeated id is not a choice: the answer is reported by id, so two
        // entries sharing one make the answer ambiguous and an empty one names nothing.
        if (choices.any { it.id.isEmpty() }) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "every choice needs an id")
        }
        if (choices.map { it.id }.toSet().size != choices.size) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "choice ids must be unique: ${choices.joinToString(",") { it.id }}",
            )
        }

        val waitMs = Args.long(call, "waitMs", DEFAULT_WAIT_MS).coerceIn(0L, MAX_WAIT_MS)
        val promptId = UUID.randomUUID().toString()

        PromptStore.register(promptId)
        PromptNotifier.post(
            context = call.context,
            promptId = promptId,
            title = title,
            text = Args.text(call, "text"),
            choices = choices,
        )

        val chosen = if (waitMs > 0) PromptStore.await(promptId, waitMs) else null
        if (waitMs > 0 && chosen == null) {
            // Nobody answered. Withdraw the notification and record the timeout, so a
            // later `status` says `timeout` rather than `unknown`.
            PromptNotifier.cancel(call.context, promptId)
            PromptStore.expire(promptId, TIMEOUT)
        }

        val outcome = chosen ?: if (waitMs > 0) TIMEOUT else "pending"

        return ApiOutcome.ok(
            JSONObject()
                .put("promptId", promptId)
                .put("result", outcome)
                .put("answered", outcome !in NON_ANSWERS)
                .put("choices", JSONArray(choices.map { it.id }))
                .put("waitedMs", waitMs),
        )
    }

    private fun status(call: ApiCall): ApiOutcome {
        val promptId = Args.text(call, "promptId")
        if (promptId.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "promptId is required")
        }

        val answer = PromptStore.result(promptId)

        return ApiOutcome.ok(
            JSONObject()
                .put("promptId", promptId)
                .put(
                    "result",
                    answer ?: if (PromptStore.isPending(promptId)) "pending" else "unknown",
                ).put("answered", answer != null && answer !in NON_ANSWERS),
        )
    }

    private fun cancel(call: ApiCall): ApiOutcome {
        val promptId = Args.text(call, "promptId")
        if (promptId.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "promptId is required")
        }

        PromptNotifier.cancel(call.context, promptId)

        // A prompt that was already answered keeps its answer: cancelling is withdrawing
        // a question, not retracting what the person said.
        val answer = PromptStore.result(promptId)
        if (answer != null && answer !in NON_ANSWERS) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("promptId", promptId)
                    .put("result", "already_answered")
                    .put("answer", answer)
                    .put("answered", true),
            )
        }

        PromptStore.expire(promptId, "cancelled")

        return ApiOutcome.ok(JSONObject().put("promptId", promptId).put("result", "cancelled"))
    }

    private const val DEFAULT_WAIT_MS = 30_000L
    private const val MAX_WAIT_MS = 300_000L
    private const val MAX_CHOICES = 3
    private const val TIMEOUT = "timeout"

    /** Outcomes that are recorded but are not an answer to the question. */
    private val NON_ANSWERS = setOf(TIMEOUT, "cancelled", "pending", "unknown")
}
