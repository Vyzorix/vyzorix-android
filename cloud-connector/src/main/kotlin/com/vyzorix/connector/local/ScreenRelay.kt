package com.vyzorix.connector.local

import com.vyzorix.screens.ScreenException
import com.vyzorix.screens.ScreenManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bridges one sealed local socket to [ScreenManager].
 *
 * The relay owns no socket and no display: the socket is the caller's, the display
 * is the manager's, and this class is the protocol in between. That is what makes
 * it testable without either.
 *
 * Authorization is the lease's `apiAllowlist`, not the socket. A screens lease
 * carries `screen_create`; a terminal lease carries everything and may therefore
 * also open a screen, which is correct — a shell is strictly more powerful.
 */
class ScreenRelay(
    private val manager: ScreenManager,
    private val allowlist: Set<String>,
    private val sendText: (String) -> Boolean,
    private val sendBinary: (ByteArray) -> Boolean,
    private val iconLoader: ((packageName: String, size: Int) -> ByteArray?)? = null,
) {
    private val owned = linkedSetOf<String>()

    fun handleControl(text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return

        when (obj.optString("type")) {
            "screens_open" -> open(obj)
            "screens_close" -> close(obj)
            "screens_resize" -> resize(obj)
            "icons_request" -> icons(obj)
        }
    }

    fun handleBinary(bytes: ByteArray) {
        val frame = ScreenFrames.decode(bytes) ?: return
        if (frame.channel != ScreenFrames.CHANNEL || frame.type != ScreenFrames.TYPE_INPUT) return

        val (screenId, body) = ScreenFrames.splitScreenId(frame.payload) ?: return
        if (screenId !in owned || body.isEmpty()) return

        val action = body[0]
        val x = ScreenFrames.shortAt(body, 1) / 65535.0
        val y = ScreenFrames.shortAt(body, 3) / 65535.0
        val x2 = ScreenFrames.shortAt(body, 5) / 65535.0
        val y2 = ScreenFrames.shortAt(body, 7) / 65535.0
        val duration = ScreenFrames.shortAt(body, 9)

        val name =
            when (action) {
                ScreenFrames.ACTION_TAP -> "tap"
                ScreenFrames.ACTION_SWIPE -> "swipe"
                ScreenFrames.ACTION_KEY -> "key"
                ScreenFrames.ACTION_TEXT -> "text"
                else -> return
            }
        val extra = body.copyOfRange(11, body.size)

        runCatching {
            manager.input(
                screenId = screenId,
                action = name,
                x = x,
                y = y,
                x2 = x2,
                y2 = y2,
                durationMs = duration,
                keycode =
                    if (name == "key" &&
                        extra.size >= 2
                    ) {
                        ScreenFrames.shortAt(extra, 0)
                    } else {
                        0
                    },
                text = if (name == "text") String(extra, Charsets.UTF_8) else "",
            )
        }
    }

    fun close() {
        for (screenId in owned.toList()) {
            manager.destroy(screenId)
        }
        owned.clear()
        detachSinks()
    }

    private fun open(obj: JSONObject) {
        val screenId = obj.optString("screenId").trim()
        if (screenId.isEmpty()) {
            error("", "invalid_args", "screenId is required")

            return
        }
        if ("screen_create" !in allowlist) {
            error(screenId, "forbidden", "this lease may not create screens")

            return
        }

        val packageName = obj.optString("package").trim()
        if (packageName.isEmpty()) {
            error(screenId, "invalid_args", "package is required")

            return
        }

        try {
            val screen =
                manager.create(
                    screenId = screenId,
                    packageName = packageName,
                    activity = obj.optString("activity").trim(),
                    width = obj.optInt("width", ScreenManager.DEFAULT_WIDTH),
                    height = obj.optInt("height", ScreenManager.DEFAULT_HEIGHT),
                    dpi = obj.optInt("dpi", ScreenManager.DEFAULT_DPI),
                    codec = obj.optString("codec").ifBlank { ScreenManager.CODEC_H264 },
                )
            owned += screenId
            attachSinks()
            sendText(
                JSONObject()
                    .put("type", "screens_opened")
                    .put("screenId", screenId)
                    .put("displayId", screen.displayId)
                    .put("width", screen.width)
                    .put("height", screen.height)
                    .put("dpi", screen.dpi)
                    .put("tier", screen.tier)
                    .put("mechanism", screen.mechanism)
                    .put("codec", screen.codec)
                    .put("maxScreens", manager.maxScreens())
                    .toString(),
            )
        } catch (e: ScreenException) {
            error(screenId, e.code, e.message)
        }
    }

    private fun close(obj: JSONObject) {
        val screenId = obj.optString("screenId")
        if (screenId.isEmpty()) return

        manager.destroy(screenId)
        owned -= screenId
        if (owned.isEmpty()) detachSinks()
        sendText(
            JSONObject()
                .put("type", "screens_closed")
                .put("screenId", screenId)
                .put("reason", obj.optString("reason").ifBlank { "user" })
                .toString(),
        )
    }

    private fun resize(obj: JSONObject) {
        // The display geometry is fixed at creation in v1; a resize is acknowledged so
        // the console does not wait for an answer that never comes.
        sendText(
            JSONObject()
                .put("type", "screens_resized")
                .put("screenId", obj.optString("screenId"))
                .put("width", obj.optInt("width"))
                .put("height", obj.optInt("height"))
                .put("dpi", obj.optInt("dpi"))
                .toString(),
        )
    }

    private fun icons(obj: JSONObject) {
        if ("launcher_apps" !in allowlist) return
        val loader = iconLoader ?: return
        val size = obj.optInt("size", 96).coerceIn(24, 192)
        val packages = obj.optJSONArray("packages") ?: JSONArray()

        for (index in 0 until packages.length()) {
            val packageName = packages.optString(index)
            if (packageName.isEmpty()) continue
            val png = runCatching { loader(packageName, size) }.getOrNull() ?: ByteArray(0)
            sendBinary(ScreenFrames.icon(packageName, png))
        }
    }

    private fun attachSinks() {
        manager.setFrameSink { screenId, bytes ->
            if (screenId in
                owned
            ) {
                sendBinary(ScreenFrames.video(screenId, ScreenFrames.TYPE_VIDEO_FRAME, bytes))
            }
        }
        manager.setErrorSink { screenId, code, detail ->
            if (screenId in owned) error(screenId, code, detail)
        }
    }

    private fun detachSinks() {
        manager.setFrameSink(null)
        manager.setErrorSink(null)
    }

    private fun error(
        screenId: String,
        code: String,
        detail: String,
    ) {
        sendText(
            JSONObject()
                .put("type", "screens_error")
                .put("screenId", screenId)
                .put("code", code)
                .put("detail", detail)
                .toString(),
        )
    }
}
