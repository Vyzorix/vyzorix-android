package com.vyzorix.connector.command

import com.vyzorix.capability.PtyBroker
import com.vyzorix.container.ContainerExec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * `LOGS_FETCH`: returns recent container output or the device's logcat.
 *
 * `logcat` is an Android binary, so it runs over the adb shell tier when that is
 * ready (uid 2000 can read the log) and falls back to the app shell otherwise.
 * Container output is `docker logs` inside the container, so it always runs in the
 * container PTY — never over the adb shell, where docker does not exist.
 */
class LogsFetchCommand(
    broker: PtyBroker,
    adbArgv: ((String) -> List<String>?)? = null,
    containerExec: ContainerExec? = null,
    timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : CommandExecutor {
    private val deviceShell =
        ShellExecExecutor(
            broker = broker,
            timeoutMs = timeoutMs,
            adbArgv = adbArgv,
            containerExec = containerExec,
        )
    private val containerShell =
        ShellExecExecutor(
            broker = broker,
            timeoutMs = timeoutMs,
            adbArgv = null,
            containerExec = containerExec,
        )

    override fun execute(args: String): CommandOutcome {
        val obj =
            runCatching { Json.parseToJsonElement(args).jsonObject }.getOrNull()
                ?: return CommandOutcome.failed("LOGS_FETCH needs source")

        val source = (obj["source"] as? JsonPrimitive)?.content?.trim().orEmpty()
        val lines =
            ((obj["lines"] as? JsonPrimitive)?.content?.toIntOrNull() ?: DEFAULT_LINES)
                .coerceIn(1, MAX_LINES)

        val command =
            when (source) {
                "logcat" -> "logcat -d -t $lines"
                "container" -> "docker logs --tail $lines \$(docker ps -q | head -n 1) 2>&1"
                else -> return CommandOutcome.failed("source must be container or logcat")
            }

        val payload = buildJsonObject { put("cmd", command) }.toString()

        return if (source == "logcat") {
            deviceShell.execute(payload)
        } else {
            containerShell.execute(payload)
        }
    }

    companion object {
        const val NAME = "LOGS_FETCH"
        private const val DEFAULT_LINES = 200
        private const val MAX_LINES = 1000
        private const val DEFAULT_TIMEOUT_MS = 20_000L
    }
}
