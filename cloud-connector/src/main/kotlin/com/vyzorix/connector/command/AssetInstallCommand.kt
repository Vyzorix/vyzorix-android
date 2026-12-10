package com.vyzorix.connector.command

import com.vyzorix.connector.update.AssetInstallRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * `ASSET_INSTALL`: the console asked this device to install one asset.
 *
 * The command carries where the bytes are, not the bytes: the device downloads from
 * the release itself, which is the same route the OTA update takes and the reason a
 * 110 MB rootfs never travels through the API.
 *
 * The executor only starts the install and answers; progress, the notification and
 * the final state come from the runner's callbacks. That is deliberate — a command
 * result that waited for a 110 MB download would look like a hang to the server.
 */
class AssetInstallCommand(
    private val handler: AssetInstallHandler,
) : CommandExecutor {
    override fun execute(args: String): CommandOutcome {
        val request =
            parse(args)
                ?: return CommandOutcome.failed(
                    "asset_install needs kind, name, url and sha256",
                )

        return if (handler.install(request)) {
            CommandOutcome.ok("accepted: ${request.kind} ${request.name}")
        } else {
            CommandOutcome.failed("another install is already running")
        }
    }

    /** Parses the command args, or null when a required field is missing. */
    fun parse(args: String): AssetInstallRequest? {
        val obj =
            runCatching { Json.parseToJsonElement(args).jsonObject }.getOrNull()
                ?: return null

        // A field that is an object or array is not a string, and `jsonPrimitive`
        // throws on one. Reading it defensively keeps a malformed command a refusal
        // rather than an exception escaping into the dispatcher.
        fun text(key: String): String =
            obj[key]
                ?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                ?.trim()
                .orEmpty()

        val kind = text("kind")
        val name = text("name")
        val url = text("url")
        val sha256 = text("sha256")
        if (listOf(kind, name, url, sha256).any { it.isEmpty() }) return null
        // The device downloads this URL itself, so a scheme it cannot fetch is a
        // refusal here rather than a failure halfway through a download.
        if (!url.startsWith("https://") && !url.startsWith("http://")) return null

        val size =
            obj["sizeBytes"]
                ?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }
                ?: 0

        return AssetInstallRequest(
            kind = kind,
            name = name,
            url = url,
            sha256 = sha256,
            sizeBytes = size.coerceAtLeast(0),
            arch = text("arch"),
            version = text("version"),
            target = text("target"),
        )
    }

    companion object {
        const val NAME = "ASSET_INSTALL"
    }
}

/**
 * Starts an install. Implemented by the app, which owns the runner, the per-kind
 * applier and the notification; the connector only knows the wire shape.
 *
 * Returns false when an install is already running, so the server reports a refusal
 * instead of a silent second install.
 */
fun interface AssetInstallHandler {
    fun install(request: AssetInstallRequest): Boolean
}
