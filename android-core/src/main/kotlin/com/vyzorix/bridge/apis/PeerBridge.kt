package com.vyzorix.bridge.apis

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The agent calling a sibling that has no UI.
 *
 * This is the mirror of the agent's own bridge: the probe exports a Messenger service
 * behind a `signature`-level permission, and this binds it, asks for one measurement and
 * returns the answer. It is how the probe is *launched headlessly* — there is no activity
 * to start, no notification for a person to tap, and nothing for the agent to interpret.
 *
 * Every failure is a named outcome, because "not installed", "refused by the platform"
 * and "did not answer" mean three different things to whoever is reading the console.
 */
internal object PeerBridge {
    const val PROBE_PACKAGE = "com.vyzorix.launchdiag"
    const val PROBE_COMPONENT = "com.vyzorix.launchdiag/.HeadlessService"

    /** Ask the probe to run its measurement and reply with the JSON. */
    const val MSG_RUN = 1

    private const val KEY_OK = "ok"
    private const val KEY_JSON = "json"
    private const val KEY_ERROR = "error"

    /**
     * Why a call produced no answer.
     *
     * The distinction matters to the caller: [NOT_PERMITTED] means the two APKs are signed
     * with different keys and nothing a person does will help, while [BIND_REFUSED] and
     * [TIMEOUT] mean the probe is installed but has never run, which one tap fixes.
     * Collapsing them into a string made `agent_report collect` tell the user to tap for a
     * signature mismatch.
     */
    enum class Failure {
        NOT_INSTALLED,
        NOT_PERMITTED,
        BIND_REFUSED,
        TIMEOUT,
        NO_ANSWER,
        INTERRUPTED,
    }

    data class Result(
        val ok: Boolean,
        val json: String?,
        val error: String?,
        val failure: Failure? = null,
    )

    fun installed(context: Context): Boolean =
        runCatching { context.packageManager.getApplicationInfo(PROBE_PACKAGE, 0) }.isSuccess

    /**
     * Binds the probe and runs one measurement.
     *
     * The bind itself is the permission check: a probe signed with another certificate is
     * refused by the package manager, which surfaces here as a [SecurityException] and is
     * reported as such rather than as a timeout.
     */
    fun run(
        context: Context,
        timeoutMs: Long = 2_000L,
    ): Result {
        if (!installed(context)) {
            return Result(false, null, "probe not installed", Failure.NOT_INSTALLED)
        }

        val done = CountDownLatch(1)
        val answer = AtomicReference<Result>()
        val replyThread = HandlerThread("vyzorix-peer-reply").apply { start() }

        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(
                    name: ComponentName?,
                    binder: IBinder?,
                ) {
                    if (binder == null) {
                        answer.set(Result(false, null, "no binder", Failure.NO_ANSWER))
                        done.countDown()

                        return
                    }

                    val reply =
                        Messenger(
                            object : Handler(replyThread.looper) {
                                override fun handleMessage(message: Message) {
                                    // The latch is released in `finally`: an answer this
                                    // side cannot parse must still end the wait, or the
                                    // caller sits out the whole timeout after replying.
                                    try {
                                        answer.set(read(message))
                                    } finally {
                                        done.countDown()
                                    }
                                }
                            },
                        )

                    val message = Message.obtain(null, MSG_RUN).apply { replyTo = reply }

                    runCatching { Messenger(binder).send(message) }
                        .onFailure {
                            answer.set(
                                Result(
                                    false,
                                    null,
                                    "send failed: ${it.message}",
                                    Failure.NO_ANSWER,
                                ),
                            )
                            done.countDown()
                        }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    answer.compareAndSet(
                        null,
                        Result(false, null, "probe disconnected", Failure.NO_ANSWER),
                    )
                    done.countDown()
                }
            }

        val intent = Intent().setComponent(ComponentName.unflattenFromString(PROBE_COMPONENT))
        val bound =
            runCatching { context.bindService(intent, connection, Context.BIND_AUTO_CREATE) }
                .getOrElse { t ->
                    // The reply thread was started for a bind that never happened; leaving
                    // it running leaked one thread per refused call.
                    replyThread.quitSafely()

                    return when (t) {
                        is SecurityException ->
                            Result(
                                false,
                                null,
                                "not permitted: ${t.message}",
                                Failure.NOT_PERMITTED,
                            )
                        else ->
                            Result(
                                false,
                                null,
                                "${t.javaClass.simpleName}: ${t.message}",
                                Failure.BIND_REFUSED,
                            )
                    }
                }

        if (!bound) {
            replyThread.quitSafely()

            return Result(false, null, "bind refused", Failure.BIND_REFUSED)
        }

        return try {
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Result(false, null, "no answer within ${timeoutMs}ms", Failure.TIMEOUT)
            } else {
                answer.get() ?: Result(false, null, "no answer", Failure.NO_ANSWER)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()

            Result(false, null, "interrupted", Failure.INTERRUPTED)
        } finally {
            runCatching { context.unbindService(connection) }
            replyThread.quitSafely()
        }
    }

    /** The probe's answer, read defensively: a bad bundle is a failure, not an exception. */
    private fun read(message: Message): Result {
        val data =
            message.peekData()
                ?: return Result(false, null, "empty reply", Failure.NO_ANSWER)

        return runCatching {
            val ok = data.getBoolean(KEY_OK, false)

            Result(ok, data.getString(KEY_JSON), if (ok) null else data.getString(KEY_ERROR))
        }.getOrElse {
            Result(false, null, "unreadable reply: ${it.javaClass.simpleName}", Failure.NO_ANSWER)
        }
    }
}
