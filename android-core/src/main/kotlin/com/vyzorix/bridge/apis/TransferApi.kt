package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resumable, hashed copies on the device, in bounded steps.
 *
 * `enqueue` records a job (re-enqueueing the same pair resumes rather than restarts),
 * `run` advances it by at most `maxBytes` so the caller controls how much work happens
 * before the next yield, and a finished job reports the SHA-256 of what it produced.
 * `list` shows progress, `cancel` stops a job, `delete` forgets it.
 *
 * This is what makes a large artefact — an evidence bundle, a pulled image — survive the
 * process being killed halfway, which on a 2 GB device is the normal case rather than the
 * exception.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_APP,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object TransferApi : ApiHandler {
    const val NAME = "transfer"

    private val ACTIONS = listOf("enqueue", "run", "list", "cancel", "delete")

    /** The smallest and largest step one `run` may take. */
    private const val MIN_STEP_BYTES = 64 * BridgeLimits.KIB
    private const val DEFAULT_STEP_BYTES = 4 * BridgeLimits.MIB

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "list")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        return when (action) {
            "list" -> list(call)
            "enqueue" -> enqueue(call)
            "run" -> run(call)
            "cancel" -> cancel(call)
            else -> delete(call)
        }
    }

    private fun list(call: ApiCall): ApiOutcome {
        val jobs = TransferQueue.list(call.context)

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "list")
                .put("jobs", JSONArray(jobs.map { it.toJson() }))
                .put("count", jobs.size),
        )
    }

    private fun enqueue(call: ApiCall): ApiOutcome {
        val source = Args.text(call, "source")
        val target = Args.text(call, "target")
        if (source.isEmpty() || target.isEmpty()) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "source and target are required",
            )
        }

        return runCatching { TransferQueue.enqueue(call.context, File(source), File(target)) }
            .fold(
                onSuccess = { job -> ApiOutcome.ok(job.toJson().put("result", "enqueued")) },
                onFailure = { t -> failure(t) },
            )
    }

    private fun run(call: ApiCall): ApiOutcome {
        val id = Args.text(call, "id")
        if (id.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "id is required")
        }

        val maxBytes =
            Args
                .long(call, "maxBytes", DEFAULT_STEP_BYTES)
                .coerceIn(MIN_STEP_BYTES, BridgeLimits.DEFAULT_CAP_BYTES)

        return runCatching { TransferQueue.run(call.context, id, maxBytes) }
            .fold(
                onSuccess = { job -> ApiOutcome.ok(job.toJson().put("result", "ran")) },
                onFailure = { t -> failure(t) },
            )
    }

    private fun cancel(call: ApiCall): ApiOutcome {
        val id = Args.text(call, "id")
        if (id.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "id is required")
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "cancelled")
                .put("cancelled", TransferQueue.cancel(call.context, id)),
        )
    }

    private fun delete(call: ApiCall): ApiOutcome {
        val id = Args.text(call, "id")
        if (id.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "id is required")
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "deleted")
                .put("deleted", TransferQueue.delete(call.context, id)),
        )
    }

    /** A refusal that names what went wrong rather than a bare failure. */
    private fun failure(t: Throwable): ApiOutcome =
        ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "${t.javaClass.simpleName}: ${t.message}")
}
