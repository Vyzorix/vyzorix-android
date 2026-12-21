package com.vyzorix.screens

import android.content.Context
import com.vyzorix.container.ContainerExec
import com.vyzorix.container.ExecResult
import com.vyzorix.container.ProotLauncher
import com.vyzorix.container.PtyContainerExec
import com.vyzorix.container.containerCommandArgs
import com.vyzorix.container.runtime.AdbShellProvisioner
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs one **device** shell command at the device's current tier.
 *
 * The command is what a user would type after `adb shell` / `su -c`; the
 * implementation supplies the transport. Production is the container's `adb`
 * client (tier 2) or `su` (tier 3); tests inject a fake.
 */
fun interface ScreenShell {
    fun exec(
        command: List<String>,
        timeoutMs: Long,
    ): ExecResult
}

/** A running stream. Closing it must stop the child, not just stop reading. */
interface ScreenStream {
    fun close()
}

/**
 * Starts a **device** command whose stdout is raw bytes.
 *
 * `screenrecord --output-format=h264` is binary, so this is a pipe, never a PTY:
 * a terminal line discipline would translate bytes and corrupt the stream.
 */
fun interface ScreenStreamer {
    fun start(
        command: List<String>,
        onBytes: (ByteArray) -> Unit,
        onExit: (Int) -> Unit,
    ): ScreenStream
}

/** The container's `adb` client, the tier-2 transport. */
class AdbScreenShell(
    private val context: Context,
    private val exec: ContainerExec = PtyContainerExec(context),
) : ScreenShell {
    override fun exec(
        command: List<String>,
        timeoutMs: Long,
    ): ExecResult = exec.run(adbShellArgv(context, command), timeoutMs)
}

/** The container's `adb` client, streaming stdout. */
class AdbScreenStreamer(
    private val context: Context,
) : ScreenStreamer {
    override fun start(
        command: List<String>,
        onBytes: (ByteArray) -> Unit,
        onExit: (Int) -> Unit,
    ): ScreenStream =
        startProcess(
            argv = containerCommandArgs(context, adbExecOutArgv(context, command)),
            env = ProotLauncher.prootEnv(context),
            onBytes = onBytes,
            onExit = onExit,
        )
}

/**
 * `su -c`, the tier-3 transport.
 *
 * Root is the only way to launch a non-exported activity and the only bootstrap
 * that does not need Wireless Debugging. SELinux is left enforcing: if a policy
 * blocks a step, the command fails and the error is reported.
 */
class RootScreenShell(
    private val su: String = RootProbe.suBinary(),
) : ScreenShell {
    override fun exec(
        command: List<String>,
        timeoutMs: Long,
    ): ExecResult {
        val process =
            runCatching {
                ProcessBuilder(listOf(su, "-c", shellCommand(command)))
                    .redirectErrorStream(true)
                    .start()
            }.getOrElse { return ExecResult(-1, "could not run su: ${it.message}") }

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            runCatching { process.destroyForcibly() }

            return ExecResult(-1, "su command timed out", timedOut = true)
        }

        val output =
            runCatching {
                process.inputStream.readBytes().toString(Charsets.UTF_8)
            }.getOrDefault("")

        return ExecResult(process.exitValue(), output)
    }
}

/** `su -c`, streaming stdout. */
class RootScreenStreamer(
    private val su: String = RootProbe.suBinary(),
) : ScreenStreamer {
    override fun start(
        command: List<String>,
        onBytes: (ByteArray) -> Unit,
        onExit: (Int) -> Unit,
    ): ScreenStream =
        startProcess(
            argv = listOf(su, "-c", shellCommand(command)),
            onBytes = onBytes,
            onExit = onExit,
        )
}

/** Root, established by running `su` rather than by finding it. */
object RootProbe {
    private val CANDIDATES =
        listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su")

    /**
     * True when `su -c id` actually runs and answers as uid 0.
     *
     * A file at `/system/xbin/su` is not proof of root: a `userdebug` build ships one
     * that SELinux refuses to execute for an untrusted app, and an existence check
     * then reports tier 3 on a device where every root-only command fails. The tier
     * is the promise the launcher makes about what it can start, so it is probed by
     * running the thing rather than by looking at it.
     */
    fun isRooted(): Boolean = CANDIDATES.any { canEscalate(it) }

    fun suBinary(): String = CANDIDATES.firstOrNull { File(it).exists() } ?: "su"

    /** Whether [binary] runs `id` and reports uid 0, within a short timeout. */
    internal fun canEscalate(binary: String): Boolean =
        runCatching {
            if (!File(binary).exists()) return false

            val process =
                ProcessBuilder(binary, "-c", "id").redirectErrorStream(true).start()
            val finished = process.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()

                return false
            }
            val output = process.inputStream.readBytes().toString(Charsets.UTF_8)

            process.exitValue() == 0 && output.contains("uid=0")
        }.getOrDefault(false)
}

/** `adb [-s serial] shell <command>`, the argv the container's adb client expects. */
internal fun adbShellArgv(
    context: Context,
    command: List<String>,
): List<String> = adbBase(context) + "shell" + command.map { shellQuote(it) }

/** `adb [-s serial] exec-out <command>`, for a binary stream. */
internal fun adbExecOutArgv(
    context: Context,
    command: List<String>,
): List<String> = adbBase(context) + "exec-out" + command.map { shellQuote(it) }

private fun adbBase(context: Context): List<String> {
    val serial = runCatching { AdbShellProvisioner.status(context).serial }.getOrDefault("")

    return buildList {
        add("adb")
        if (serial.isNotEmpty()) {
            add("-s")
            add(serial)
        }
    }
}

/** Quote one argv word for `su -c`. */
internal fun shellQuote(word: String): String =
    if (word.matches(Regex("[A-Za-z0-9_@%+=:,./-]+"))) {
        word
    } else {
        "'" + word.replace("'", "'\\''") + "'"
    }

internal fun shellCommand(command: List<String>): String =
    command.joinToString(" ") {
        shellQuote(it)
    }

/**
 * A child process whose stdout is delivered as bytes.
 *
 * stderr is drained, not merged: merging it into the H.264 stream would corrupt
 * the decoder with `screenrecord`'s diagnostics. It is logged by the caller
 * instead.
 */
private fun startProcess(
    argv: List<String>,
    env: List<String> = emptyList(),
    onBytes: (ByteArray) -> Unit,
    onExit: (Int) -> Unit,
): ScreenStream {
    val builder = ProcessBuilder(argv)
    for (entry in env) {
        val cut = entry.indexOf('=')
        if (cut > 0) builder.environment()[entry.substring(0, cut)] = entry.substring(cut + 1)
    }
    val process =
        runCatching { builder.start() }
            .getOrElse {
                onExit(-1)

                return object : ScreenStream {
                    override fun close() = Unit
                }
            }

    val closed = AtomicBoolean(false)

    val reader =
        Thread {
            val buffer = ByteArray(16 * 1024)
            try {
                process.inputStream.use { input ->
                    while (!closed.get()) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read > 0) onBytes(buffer.copyOf(read))
                    }
                }
            } catch (_: Exception) {
                // The child was killed or the pipe closed; the waiter reports the exit.
            }
        }.also {
            it.isDaemon = true
            it.start()
        }

    val stderr =
        Thread {
            runCatching { process.errorStream.readBytes() }
        }.also {
            it.isDaemon = true
            it.start()
        }

    val waiter =
        Thread {
            val code = runCatching { process.waitFor() }.getOrDefault(-1)
            if (!closed.get()) onExit(code)
        }.also {
            it.isDaemon = true
            it.start()
        }

    return object : ScreenStream {
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { process.destroy() }
            runCatching { reader.join(500) }
            runCatching { stderr.join(500) }
            runCatching { waiter.join(500) }
        }
    }
}
