package com.vyzorix.connector.command

import android.content.Context
import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.container.runtime.AdbShellProvisioner
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The `SHELL_*` command executors: wireless-debugging shell provisioning from the
 * server, with the pairing code carried once.
 *
 * `SHELL_ENABLE` blocks until the device has paired, connected and verified, because
 * the result *is* the outcome — ready, or the step that failed. The status file is
 * updated as each step runs, so `SHELL_STATUS` can report progress meanwhile.
 */
object ShellCommands {
    /**
     * `SHELL_ENABLE` — args: `{"code":"123456"}`.
     *
     * There is no `host` argument. The device pairs only with its own adbd, discovered
     * over mDNS; accepting a host here let a signed command point the pairing at a
     * different adb server, which is a privilege-escalation path for anyone who holds
     * the server key (and the pairing code, which the console sees). A `host` field in
     * an old frame is ignored rather than honoured.
     */
    class Enable(
        private val context: Context,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val obj =
                runCatching { CloudJson.json.parseToJsonElement(args).jsonObject }.getOrNull()
            val code = (obj?.get("code") as? JsonPrimitive)?.content.orEmpty()

            val status = AdbShellProvisioner.enableBlocking(context, code)
            if (status.state == AdbShellProvisioner.State.READY) {
                return CommandOutcome.ok(
                    "shell ready (${status.done.joinToString(" → ")}); serial=${status.serial}",
                )
            }

            val reason = status.error.ifEmpty { "unknown error" }

            return CommandOutcome.failed("shell setup failed at '${status.step}': $reason")
        }
    }

    /** `SHELL_DISABLE` — switch the shell tier off. */
    class Disable(
        private val context: Context,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            AdbShellProvisioner.disable(context)

            return CommandOutcome.ok("shell disabled; the pairing key is kept for a re-enable")
        }
    }

    /** `SHELL_STATUS` — the provisioning state, as JSON. */
    class Status(
        private val context: Context,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome =
            CommandOutcome.ok(AdbShellProvisioner.status(context).toJson().toString())
    }
}
