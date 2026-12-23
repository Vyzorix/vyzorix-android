package com.vyzorix.bridge.apis

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import org.json.JSONObject

/**
 * Acts on one node: tap, long-press, or type into it.
 *
 * The selector must be unambiguous — two matches are a refusal, not a guess, because
 * tapping the wrong button on a device is not recoverable. `expectedPackage` is the guard
 * that makes automation safe on a device where anything can steal focus: if the active
 * window is not the app the caller expected, nothing is touched. `dryRun` reports the
 * match it *would* act on.
 *
 * Unavailability is reported as a result, not an error: "the service is off" is a fact
 * about the device, not a failure of the call.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_SENSITIVE,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object UiTapApi : ApiHandler {
    const val NAME = "ui_tap"

    private val ACTIONS = listOf("tap", "long_press", "set_text")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "tap")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        return when (val target = resolve(call)) {
            is Target.Refused -> target.outcome
            is Target.Ready -> act(call, action, target)
        }
    }

    /** The node to act on, or the reason nothing can be. */
    private sealed class Target {
        class Ready(
            val node: AccessibilityNodeInfo,
            val packageName: String,
        ) : Target()

        class Refused(
            val outcome: ApiOutcome,
        ) : Target()
    }

    /**
     * Finds the one node the selector names.
     *
     * Every refusal is a result rather than an error, because each one is a fact about
     * the device: the service is off, no window is up, the wrong app is in front, or the
     * selector matched nothing. Only an ambiguous selector is the caller's mistake.
     */
    private fun resolve(call: ApiCall): Target {
        if (!AccessibilityTree.available()) {
            return Target.Refused(
                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "unavailable")
                        .put("detail", "the accessibility service is not enabled"),
                ),
            )
        }

        val text = Args.text(call, "text")
        val viewId = Args.text(call, "viewId")
        val description = Args.text(call, "contentDescription")

        if (text.isEmpty() && viewId.isEmpty() && description.isEmpty()) {
            return Target.Refused(
                ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "one of text, viewId or contentDescription is required",
                ),
            )
        }

        val root =
            AccessibilityTree.root()
                ?: return Target.Refused(
                    ApiOutcome.ok(
                        JSONObject().put("result", "empty").put("detail", "no active window"),
                    ),
                )

        val expected = Args.text(call, "expectedPackage")
        val active = root.packageName?.toString().orEmpty()
        if (expected.isNotEmpty() && !active.equals(expected, ignoreCase = true)) {
            return Target.Refused(
                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "wrong_window")
                        .put("expected", expected)
                        .put("active", active)
                        .put("detail", "nothing was touched; the expected app is not in front"),
                ),
            )
        }

        val matches = AccessibilityTree.find(root, text, viewId, description)
        if (matches.isEmpty()) {
            return Target.Refused(
                ApiOutcome.ok(
                    JSONObject()
                        .put("result", "no_match")
                        .put("detail", "nothing on screen matches that selector"),
                ),
            )
        }
        if (matches.size > 1) {
            return Target.Refused(
                ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "${matches.size} nodes match; refine the selector",
                ),
            )
        }

        return Target.Ready(matches.first(), active)
    }

    /** Acts on a resolved node, or reports what it would do. */
    private fun act(
        call: ApiCall,
        action: String,
        target: Target.Ready,
    ): ApiOutcome {
        if (Args.bool(call, "dryRun", false)) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "matched")
                    .put("wouldAct", action)
                    .put("package", target.packageName)
                    .put("node", describe(target.node)),
            )
        }

        return when (action) {
            "long_press" ->
                perform(target.node, AccessibilityNodeInfo.ACTION_LONG_CLICK, "long_pressed")
            "set_text" -> setText(call, target.node)
            else -> perform(target.node, AccessibilityNodeInfo.ACTION_CLICK, "tapped")
        }
    }

    private fun setText(
        call: ApiCall,
        node: AccessibilityNodeInfo,
    ): ApiOutcome {
        val value = Args.text(call, "value")
        if (value.isEmpty()) {
            return ApiOutcome.fail(BridgeErrorKind.INVALID_ARGS, "value is required for set_text")
        }

        val target =
            editableTarget(node)
                ?: return ApiOutcome.ok(
                    JSONObject()
                        .put("result", "not_editable")
                        .put("detail", "no editable node at or above the match"),
                )

        val args =
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }

        return if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            ApiOutcome.ok(
                JSONObject()
                    .put("result", "text_set")
                    // Characters, not bytes: the argument is a CharSequence and a
                    // multi-byte character would have made "bytes" a lie.
                    .put("chars", value.length),
            )
        } else {
            ApiOutcome.ok(
                JSONObject().put("result", "not_editable").put("detail", "set_text refused"),
            )
        }
    }

    private fun perform(
        node: AccessibilityNodeInfo,
        action: Int,
        result: String,
    ): ApiOutcome {
        var candidate: AccessibilityNodeInfo? = node
        var hops = 0

        while (candidate != null && hops < MAX_ANCESTOR_HOPS) {
            if (candidate.performAction(action)) {
                return ApiOutcome.ok(JSONObject().put("result", result).put("hops", hops))
            }
            candidate = candidate.parent
            hops++
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "not_actionable")
                .put("detail", "no clickable node at or above the match"),
        )
    }

    private fun editableTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var candidate: AccessibilityNodeInfo? = node
        var hops = 0

        while (candidate != null && hops < MAX_ANCESTOR_HOPS) {
            if (candidate.isEditable) return candidate
            candidate = candidate.parent
            hops++
        }

        return null
    }

    private fun describe(node: AccessibilityNodeInfo): JSONObject =
        JSONObject()
            .put("className", node.className ?: JSONObject.NULL)
            .put("text", node.text?.toString() ?: JSONObject.NULL)
            .put("viewId", node.viewIdResourceName ?: JSONObject.NULL)
            .put("clickable", node.isClickable)

    private const val MAX_ANCESTOR_HOPS = 6
}
