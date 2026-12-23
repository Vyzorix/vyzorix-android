package com.vyzorix.bridge.apis

import android.content.Context
import com.vyzorix.container.ContainerExec
import com.vyzorix.container.runtime.AdbShellProvisioner

/**
 * The device's own shell (uid 2000), when the wireless-debugging tier is ready.
 *
 * A handful of things are only possible from there — `dumpstate`, the full logcat, the
 * package manager — and they are exactly the things an app uid cannot fake. The tier is
 * optional by design: it needs a one-time pairing a person performs, so every caller has
 * to keep working without it and say what it could not do.
 *
 * The interface lives here rather than in the connector because the APIs that need it are
 * here, and the connector is what installs an implementation — see [ShellTierHolder].
 */
interface ShellTier {
    fun available(context: Context): Boolean

    /** Runs one command through the device's shell; never throws. */
    fun run(
        context: Context,
        command: String,
        timeoutMs: Long,
    ): ShellRun
}

/** What one shell command produced, or why it could not run. */
data class ShellRun(
    val exit: Int,
    val output: String,
    val timedOut: Boolean,
    val error: String?,
)

/**
 * Where the connector publishes the shell tier.
 *
 * Nothing here reaches for the tier directly: an unpaired device has none, and a caller
 * that assumed otherwise would fail at the moment it mattered. `install(null)` is the
 * honest state when the pairing is removed.
 */
object ShellTierHolder {
    @Volatile
    private var tier: ShellTier? = null

    fun install(tier: ShellTier?) {
        this.tier = tier
    }

    fun get(): ShellTier? = tier
}

/**
 * The real tier: `adb` inside the container, as the device's shell user.
 *
 * Both halves already existed — [AdbShellProvisioner] produces the argv and knows whether
 * the pairing is ready, and the container runs it — so this is only the adapter that lets
 * a bridge API use them.
 */
class AdbShellTier(
    private val exec: ContainerExec,
) : ShellTier {
    override fun available(context: Context): Boolean = AdbShellProvisioner.isReady(context)

    override fun run(
        context: Context,
        command: String,
        timeoutMs: Long,
    ): ShellRun {
        val argv =
            AdbShellProvisioner.shellArgv(context, command)
                ?: return ShellRun(-1, "", false, "the shell tier is not paired")

        val result =
            runCatching { exec.run(argv, timeoutMs) }
                .getOrElse {
                    return ShellRun(-1, "", false, "${it.javaClass.simpleName}: ${it.message}")
                }

        return ShellRun(result.exit, result.output, result.timedOut, null)
    }
}
