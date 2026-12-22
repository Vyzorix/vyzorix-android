package com.vyzorix.bridge.apis

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The app's accessibility service, published for the UI APIs.
 *
 * The service is deliberately inert — it subscribes to no events, so enabling it changes
 * nothing about how the device behaves — but `rootInActiveWindow` can be read on demand,
 * which is all `ui_read` and `ui_tap` need. Holding it here rather than in the app module
 * keeps the bridge free of app-module types.
 *
 * A static reference to a Service is normally a leak. This one is not: the service is a
 * system-bound singleton, it detaches itself here on both `onUnbind` and `onDestroy`, and
 * there is exactly one per process. Holding it is the only way a bridge API can reach the
 * active window without the app module depending on the bridge's callers.
 */
@SuppressLint("StaticFieldLeak")
object AccessibilityTree {
    @Volatile
    private var service: AccessibilityService? = null

    fun attach(service: AccessibilityService) {
        this.service = service
    }

    fun detach() {
        service = null
    }

    fun available(): Boolean = service != null

    /** The active window's tree, or null when the service is not enabled. */
    fun root(): AccessibilityNodeInfo? = service?.rootInActiveWindow

    /**
     * Nodes matching a selector. All three arguments are optional; a selector with none
     * set matches nothing, so an empty selector can never mean "everything".
     */
    fun find(
        root: AccessibilityNodeInfo,
        text: String = "",
        viewId: String = "",
        description: String = "",
        max: Int = 8,
    ): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        collect(root, text, viewId, description, out, 0, max)

        return out
    }

    private fun collect(
        node: AccessibilityNodeInfo,
        text: String,
        viewId: String,
        description: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        max: Int,
    ) {
        if (depth > MAX_DEPTH || out.size >= max) return

        val nodeText = node.text?.toString().orEmpty()
        val nodeDescription = node.contentDescription?.toString().orEmpty()
        val nodeId = node.viewIdResourceName.orEmpty()

        val hit =
            (text.isNotEmpty() && nodeText.equals(text, ignoreCase = true)) ||
                (
                    description.isNotEmpty() &&
                        nodeDescription.equals(
                            description,
                            ignoreCase = true,
                        )
                ) ||
                (viewId.isNotEmpty() && nodeId.endsWith(viewId))

        if (hit) out.add(node)

        for (index in 0 until node.childCount) {
            node
                .getChild(
                    index,
                )?.let { collect(it, text, viewId, description, out, depth + 1, max) }
        }
    }

    private const val MAX_DEPTH = 12
}
