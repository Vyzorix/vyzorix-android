package com.vyzorix.container

import android.content.Context
import com.vyzorix.capability.PtyBroker
import com.vyzorix.capability.PtyReader
import com.vyzorix.capability.PtyRequest
import com.vyzorix.capability.PtyResult
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What a one-shot container command produced. */
data class ExecResult(
    val exit: Int,
    val output: String,
    val timedOut: Boolean = false,
) {
    val ok: Boolean get() = !timedOut && exit == 0
}

/**
 * Runs one command inside the container and returns its output.
 *
 * An interface so the wireless-debugging flow can be tested without a device: the
 * interesting part is the sequence (pair, connect, verify), not the PTY plumbing.
 */
fun interface ContainerExec {
    fun run(
        argv: List<String>,
        timeoutMs: Long,
    ): ExecResult
}

/**
 * The argv for a one-shot command inside the container.
 *
 * Same proot shape as [ProotLauncher.loginShellArgs] — the overlay binds, `env -i`,
 * then the command — without a shell. Used by the wireless-debugging flow to run
 * the bundled `adb`, and by anything else that needs one command, not a terminal.
 */
fun containerCommandArgs(
    context: Context,
    argv: List<String>,
    workingDir: String = "/root",
): List<String> {
    val args =
        mutableListOf(
            ProotLauncher.prootBinary(context).absolutePath,
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r",
            ProotLauncher.rootfs(context).absolutePath,
        )

    for (bind in ProotLauncher.binds(context)) {
        args += "-b"
        args += bind
    }

    args +=
        listOf(
            "-w",
            workingDir,
            "/usr/bin/env",
            "-i",
            "HOME=/root",
            "TERM=dumb",
            "LANG=C.UTF-8",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        )
    args += argv

    return args
}

/**
 * [ContainerExec] over a PTY, the same mechanism `SHELL_EXEC` uses.
 *
 * `argv` is the command as it should appear inside the container; [containerCommandArgs]
 * wraps it in the proot invocation.
 */
class PtyContainerExec(
    private val context: Context,
    private val broker: PtyBroker = PtyBroker(),
    private val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
) : ContainerExec {
    override fun run(
        argv: List<String>,
        timeoutMs: Long,
    ): ExecResult {
        val request =
            PtyRequest(
                executable = ProotLauncher.prootBinary(context).absolutePath,
                arguments = containerCommandArgs(context, argv),
                environment = ProotLauncher.prootEnv(context) + "TERM=dumb",
            )

        val opened =
            broker.open(
                sessionId = "exec-${UUID.randomUUID()}",
                deviceId = ONE_SHOT_DEVICE,
                userId = ONE_SHOT_OPERATOR,
                request = request,
            )
        if (opened is PtyResult.Err) {
            return ExecResult(-1, "could not start: ${opened.error.detail}")
        }

        val channel = (opened as PtyResult.Ok).value
        val session = broker.sessionForChannel(channel) ?: return ExecResult(-1, "channel vanished")

        val capture = Capture(maxOutputBytes)
        val exited = CountDownLatch(1)
        val code = intArrayOf(-1)
        val reader =
            PtyReader(
                session = session,
                onOutput = { bytes -> capture.write(bytes) },
                onExit = { c ->
                    code[0] = c
                    exited.countDown()
                },
            )
        reader.start()

        val finished = exited.await(timeoutMs, TimeUnit.MILLISECONDS)
        broker.close(channel)
        reader.awaitStopped(SHUTDOWN_WAIT_MS)

        return ExecResult(code[0], capture.text(), timedOut = !finished)
    }

    private class Capture(
        private val maxBytes: Int,
    ) {
        private val buffer = ByteArrayOutputStream()
        private var truncated = false

        @Synchronized
        fun write(bytes: ByteArray) {
            val room = maxBytes - buffer.size()
            if (room <= 0) {
                truncated = true

                return
            }
            val take = minOf(room, bytes.size)
            buffer.write(bytes, 0, take)
            if (take < bytes.size) truncated = true
        }

        @Synchronized
        fun text(): String {
            val body = buffer.toString(Charsets.UTF_8.name())

            return body + if (truncated) "\n[output truncated at $maxBytes bytes]" else ""
        }
    }

    companion object {
        private const val DEFAULT_MAX_OUTPUT_BYTES = 64 * 1024
        private const val ONE_SHOT_DEVICE = ""
        private const val ONE_SHOT_OPERATOR = ""
        private const val SHUTDOWN_WAIT_MS = 2_000L
    }
}
