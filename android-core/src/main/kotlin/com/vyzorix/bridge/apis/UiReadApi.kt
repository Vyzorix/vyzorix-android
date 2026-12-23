package com.vyzorix.bridge.apis

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * The current UI tree, so the agent can see what a person would see.
 *
 * `action=tree` is the bounded breadth-first dump; `action=find` returns just the nodes
 * matching a selector, which is what a caller checking "did the dialog appear?" wants.
 * Both need the accessibility service and report `unavailable` without it, because that
 * means something different from an empty tree.
 *
 * This is what turns a prompt into a completed action: ask with a notification, then read
 * the screen to confirm the dialog actually appeared.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object UiReadApi : ApiHandler {
    const val NAME = "ui_read"

    private val ACTIONS = listOf("tree", "find")

    override fun handle(call: ApiCall): ApiOutcome {
        val action =
            Args.action(call, ACTIONS, default = "tree")
                ?: return Args.unknownAction(Args.text(call, "action"), ACTIONS)

        if (!AccessibilityTree.available()) {
            return ApiOutcome.ok(
                JSONObject()
                    .put("result", "unavailable")
                    .put("detail", "the accessibility service is not enabled")
                    .put("nodes", JSONArray()),
            )
        }

        val root =
            AccessibilityTree.root()
                ?: return ApiOutcome.ok(
                    JSONObject()
                        .put("result", "empty")
                        .put("detail", "no active window")
                        .put("nodes", JSONArray()),
                )

        if (action == "find") {
            val text = Args.text(call, "text")
            val viewId = Args.text(call, "viewId")
            val description = Args.text(call, "contentDescription")

            if (text.isEmpty() && viewId.isEmpty() && description.isEmpty()) {
                return ApiOutcome.fail(
                    com.vyzorix.bridge.BridgeErrorKind.INVALID_ARGS,
                    "find needs one of text, viewId or contentDescription",
                )
            }

            val matches = AccessibilityTree.find(root, text, viewId, description)
            val nodes = JSONArray()
            matches.forEachIndexed { index, node -> nodes.put(describe(node, 0, index)) }

            return ApiOutcome.ok(
                JSONObject()
                    .put("result", if (matches.isEmpty()) "no_match" else "ok")
                    .put("package", root.packageName ?: JSONObject.NULL)
                    .put("nodes", nodes)
                    .put("count", nodes.length()),
            )
        }

        val maxNodes = Args.int(call, "maxNodes", DEFAULT_MAX_NODES).coerceIn(1, MAX_NODES)
        val nodes = JSONArray()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var cutByDepth = false

        while (queue.isNotEmpty() && nodes.length() < maxNodes) {
            val (node, depth) = queue.removeFirst()
            nodes.put(describe(node, depth, nodes.length()))

            if (depth >= MAX_DEPTH) {
                // A node at the depth limit with children means the dump is incomplete
                // even though the queue may be empty when the loop ends.
                if (node.childCount > 0) cutByDepth = true

                continue
            }
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { queue.add(it to depth + 1) }
            }
        }

        return ApiOutcome.ok(
            JSONObject()
                .put("result", "ok")
                .put("package", root.packageName ?: JSONObject.NULL)
                .put("nodes", nodes)
                .put("count", nodes.length())
                .put("truncated", queue.isNotEmpty() || cutByDepth),
        )
    }

    private fun describe(
        node: AccessibilityNodeInfo,
        depth: Int,
        index: Int,
    ): JSONObject {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        return JSONObject()
            .put("index", index)
            .put("depth", depth)
            .put("className", node.className ?: JSONObject.NULL)
            .put("text", node.text?.toString() ?: JSONObject.NULL)
            .put("contentDescription", node.contentDescription?.toString() ?: JSONObject.NULL)
            .put("viewId", node.viewIdResourceName ?: JSONObject.NULL)
            .put("clickable", node.isClickable)
            .put("enabled", node.isEnabled)
            .put("editable", node.isEditable)
            .put("bounds", "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}")
    }

    private const val DEFAULT_MAX_NODES = 400
    private const val MAX_NODES = 2000
    private const val MAX_DEPTH = 12
}
