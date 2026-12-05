package com.vyzorix.connector.command

import android.content.Context
import com.vyzorix.container.runtime.RuntimeProvisioner

/**
 * The `DOCKER_*` command executors: the server's way to switch docker on without a
 * shell on the device.
 *
 * ## Why this exists
 *
 * Enabling docker needs three assets that are not in the APK (the userspace, gVisor
 * and the engine). The bridge API `container_runtime_set` can do it from inside the
 * device, but a estate operator has no shell there — so the same provisioning is
 * reachable as a command the server dispatches.
 *
 * ## Why `DOCKER_ENABLE` blocks
 *
 * The command plane expects a result, and the result *is* the outcome: ready, or the
 * step that failed. `SHELL_EXEC` already blocks for the same reason. The provisioning
 * status file is updated as each step runs, so `DOCKER_STATUS` reports progress from
 * another dispatch while this one is still working.
 */
object DockerCommands {
    /** `DOCKER_ENABLE` — install the runtime assets and switch docker on. */
    class Enable(
        private val context: Context,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            val status = RuntimeProvisioner.enableBlocking(context)

            if (status.state == RuntimeProvisioner.State.READY) {
                return CommandOutcome.ok(
                    "docker ready (${status.done.joinToString(" → ")}); " +
                        "the next terminal starts the engine",
                )
            }

            val reason = status.error.ifEmpty { "unknown error" }

            return CommandOutcome.failed("provisioning failed at '${status.step}': $reason")
        }
    }

    /** `DOCKER_DISABLE` — switch docker off. The engine stops with the next shell. */
    class Disable(
        private val context: Context,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome {
            RuntimeProvisioner.disable(context)

            return CommandOutcome.ok("docker disabled; the next terminal starts without the engine")
        }
    }

    /** `DOCKER_STATUS` — the provisioning state, as JSON. */
    class Status(
        private val context: Context,
    ) : CommandExecutor {
        override fun execute(args: String): CommandOutcome =
            CommandOutcome.ok(RuntimeProvisioner.status(context).toJson().toString())
    }
}
