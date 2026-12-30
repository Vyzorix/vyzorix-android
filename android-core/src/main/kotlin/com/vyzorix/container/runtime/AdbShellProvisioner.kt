package com.vyzorix.container.runtime

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.vyzorix.container.ContainerConfig
import com.vyzorix.container.adb.AdbPairingClient
import com.vyzorix.container.adb.AdbPairingKey
import com.vyzorix.container.adb.PairingSpake2
import com.vyzorix.container.ContainerExec
import com.vyzorix.container.ExecResult
import com.vyzorix.container.PtyContainerExec
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns "wireless debugging is on" into a shell the app can use, with one code.
 *
 * ## The flow
 *
 *  1. the user enables Developer options → Wireless Debugging;
 *  2. the user enters the pairing code once (the pairing *port* is discovered over
 *     mDNS, so it does not have to be typed);
 *  3. the device installs the `adb` client, pairs, connects and verifies with
 *     `adb shell echo`, and records the serial;
 *  4. after that the toggle needs no code: the pairing key persists in the
 *     container's `~/.android`, so a re-enable only re-discovers the connect port.
 *
 * The state is persisted (`files/runtime/adb-shell.json`) and read by the bridge API
 * and the command plane, the same shape the docker provisioner uses.
 *
 * ## What it is not
 *
 * `adb shell` runs as uid 2000 (`shell`), not root. It reaches `pm`, `am`,
 * `dumpsys`, the full logcat and the platform's shell tools; it does not reach
 * `/data` or the app's private tree. That is tier 2; root stays tier 3.
 */
object AdbShellProvisioner {
    private const val TAG = "AdbShell"

    enum class State(
        val wire: String,
    ) {
        IDLE("idle"),
        RUNNING("running"),
        READY("ready"),
        DISABLED("disabled"),
        FAILED("failed"),
    }

    data class Status(
        val state: State,
        val step: String,
        val done: List<String>,
        val error: String,
        val updatedAt: Long,
        val host: String,
        val serial: String,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("state", state.wire)
                .put("step", step)
                .put("done", JSONArray(done))
                .put("error", error)
                .put("updatedAt", updatedAt)
                .put("host", host)
                .put("serial", serial)
    }

    private const val KEY_TIMEOUT_MS = 15_000L

    private const val STEP_ADB = "adb"
    private const val STEP_WIRELESS = "wireless"
    private const val STEP_DISCOVER = "discover"
    private const val STEP_PAIR = "pair"
    private const val STEP_CONNECT = "connect"
    private const val STEP_VERIFY = "verify"
    private const val STEP_DONE = "ready"

    /** The runner. Production is a PTY in the container; tests inject a fake. */
    @Volatile
    var exec: ContainerExec? = null

    /** The asset step. A property so a test can stand in an installed client. */
    @Volatile
    var ensureAdb: (Context) -> Boolean = { installAdb(it) }

    /** Reads the platform's wireless-debugging switch. */
    @Volatile
    var wirelessEnabled: (Context) -> Boolean = { context ->
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) != 0
    }

    @Volatile
    private var running: Thread? = null

    private val lock = Any()

    fun status(context: Context): Status = read(statusFile(context))

    /** True when a verified shell is available. */
    fun isReady(context: Context): Boolean =
        status(context).let { it.state == State.READY && it.serial.isNotEmpty() }

    /** Starts provisioning in the background; returns the status at call time. */
    fun startEnable(
        context: Context,
        code: String,
    ): Status {
        synchronized(lock) {
            running?.let { if (it.isAlive) return status(context) }
            val thread =
                Thread(
                    { runEnable(context.applicationContext, code) },
                    "vyzorix-adb-shell",
                ).apply { isDaemon = true }
            running = thread
            thread.start()
        }

        return status(context)
    }

    /** The blocking form, for the command plane. */
    fun enableBlocking(
        context: Context,
        code: String,
    ): Status {
        synchronized(lock) {
            running?.let { thread ->
                if (thread.isAlive && thread !== Thread.currentThread()) {
                    thread.join()
                    return status(context)
                }
            }
        }

        return runEnable(context.applicationContext, code)
    }

    /** Switches the shell off. The pairing key is kept, so a re-enable needs no code. */
    fun disable(context: Context): Status {
        run(
            context,
            listOf(
                ADB_ENV,
                "LD_LIBRARY_PATH=${AdbShellInstaller.ADB_LIB_IN_CONTAINER}",
                AdbShellInstaller.ADB_BIN_IN_CONTAINER,
                "kill-server",
            ),
            DISABLE_TIMEOUT_MS,
        )

        return write(
            context,
            Status(
                state = State.DISABLED,
                step = STEP_DONE,
                done = emptyList(),
                error = "",
                updatedAt = System.currentTimeMillis(),
                host = status(context).host,
                serial = "",
            ),
        )
    }

    /**
     * The argv for one command over the shell, or null when no shell is ready.
     *
     * Used by `SHELL_EXEC` when the shell tier is on: the command runs as uid 2000
     * on the device instead of as the app.
     */
    fun shellArgv(
        context: Context,
        command: String,
    ): List<String>? {
        val status = status(context)
        if (status.state != State.READY || status.serial.isEmpty()) return null

        return listOf(
            ADB_ENV,
            "LD_LIBRARY_PATH=${AdbShellInstaller.ADB_LIB_IN_CONTAINER}",
            AdbShellInstaller.ADB_BIN_IN_CONTAINER,
            "-s",
            status.serial,
            "shell",
            command,
        )
    }

    /** The tier hint this state implies: 2 when a shell is ready, 1 otherwise. */
    fun tierHint(context: Context): Int = if (isReady(context)) TIER_SHELL else TIER_UNROOTED

    private fun runEnable(
        context: Context,
        code: String,
    ): Status {
        val done = mutableListOf<String>()
        var step = STEP_ADB

        fun progress(): Status =
            write(
                context,
                Status(
                    state = State.RUNNING,
                    step = step,
                    done = done.toList(),
                    error = "",
                    updatedAt = System.currentTimeMillis(),
                    host = status(context).host,
                    serial = "",
                ),
            )

        progress()

        return try {
            if (!ensureAdb(context)) {
                error("the adb client could not be installed")
            }
            done += STEP_ADB
            step = STEP_WIRELESS
            progress()

            if (!wirelessEnabled(context)) {
                error("wireless debugging is off: enable Developer options → Wireless debugging")
            }
            done += STEP_WIRELESS
            step = STEP_DISCOVER
            progress()

            val discovered = discover(context)
            done += STEP_DISCOVER
            step = STEP_PAIR
            progress()

            if (code.isNotEmpty()) {
                pair(context, discovered, code)
            }
            done += STEP_PAIR
            step = STEP_CONNECT
            progress()

            val serial = connect(context, discovered)
            done += STEP_CONNECT
            step = STEP_VERIFY
            progress()

            verify(context, serial)
            done += STEP_VERIFY

            write(
                context,
                Status(
                    state = State.READY,
                    step = STEP_DONE,
                    done = done,
                    error = "",
                    updatedAt = System.currentTimeMillis(),
                    host = serial.substringBefore(":"),
                    serial = serial,
                ),
            )
        } catch (e: Exception) {
            Log.e(TAG, "wireless debugging setup failed at $step", e)
            write(
                context,
                Status(
                    state = State.FAILED,
                    step = step,
                    done = done,
                    error = e.message ?: e.javaClass.simpleName,
                    updatedAt = System.currentTimeMillis(),
                    host = status(context).host,
                    serial = "",
                ),
            )
        }
    }

    /** What mDNS advertised: the pairing service, the connect service, and the host. */
    private data class Discovered(
        val pairing: String?,
        val connect: String?,
        val host: String,
    )

    /**
     * Finds the device's own pairing and connect services over mDNS.
     *
     * There is deliberately no caller-supplied host. The only peer this may ever pair
     * with is the device's own adbd, and an override is exactly how a signed command
     * could have pointed the pairing at someone else's adb server. The mDNS record is
     * the device's own advertisement, so it cannot be redirected by the caller.
     */
    private fun discover(context: Context): Discovered {
        // The platform's own mDNS first: adbd advertises both ports, so the number in the Settings
        // dialog never has to be transcribed, and this does not depend on a multicast socket
        // working inside proot (which is what used to fail).
        val pairingPort = AdbMdnsDiscovery.port(context, AdbMdnsDiscovery.TLS_PAIRING)
        val connectPort = AdbMdnsDiscovery.port(context, AdbMdnsDiscovery.TLS_CONNECT)
        if (pairingPort != null || connectPort != null) {
            Log.i(
                TAG,
                "mdns via NsdManager: pairing=$pairingPort connect=$connectPort",
            )

            return Discovered(
                pairing = pairingPort?.let { "127.0.0.1:$it" },
                connect = connectPort?.let { "127.0.0.1:$it" },
                host = "127.0.0.1",
            )
        }

        val services = run(context, mdnsArgv(), MDNS_TIMEOUT_MS).output
        val pairing = hostPort(services, "_adb-tls-pairing._tcp")
        val connect = hostPort(services, "_adb-tls-connect._tcp")
        val host =
            when {
                pairing != null -> pairing.substringBefore(":")
                connect != null -> connect.substringBefore(":")
                else -> ""
            }

        return Discovered(pairing, connect, host)
    }

    private fun pair(
        context: Context,
        discovered: Discovered,
        code: String,
    ) {
        // In process first: the code is the only thing a person reads off the phone, the port came
        // from the device's own mDNS, and the crypto travels with the app (third_party/boringssl).
        // The adb binary stays as the fallback for a build without the plugin.
        val pairingPort = discovered.pairing?.substringAfterLast(':')?.toIntOrNull()
        if (code.isNotEmpty() && pairingPort != null && PairingSpake2.available()) {
            val key = AdbPairingKey.get(context)
            val paired = AdbPairingClient("127.0.0.1", pairingPort, code, key).use { it.start() }
            if (!paired) {
                error("in-process pairing was refused: wrong code, or the dialog closed")
            }
            installKey(context, key)
            Log.i(TAG, "paired in process on 127.0.0.1:" + pairingPort + "; adb key installed")

            return
        }

        val target =
            discovered.pairing ?: discovered.host.ifEmpty {
                error("no pairing service found; open 'Pair device with pairing code'")
            }
        val paired = run(context, pairArgv(target, code), PAIR_TIMEOUT_MS)
        if (!paired.ok) {
            error("adb pair failed: ${tail(paired.output)}")
        }
    }

    /**
     * Writes the paired identity where the container's `adb` looks for it.
     *
     * <p>Pairing registered the *public* half with adbd, so `adb connect` is only trusted if it
     * presents the matching private half. Both files travel as base64 so a heredoc cannot mangle
     * the PEM's newlines.
     */
    private fun installKey(
        context: Context,
        key: AdbPairingKey,
    ) {
        val encoder = java.util.Base64.getEncoder()
        val private = encoder.encodeToString(key.privateKeyPem.toByteArray(Charsets.UTF_8))
        val public = encoder.encodeToString((key.publicKeyLine + "\n").toByteArray(Charsets.UTF_8))
        val script =
            "mkdir -p \"\$HOME/.android\" && chmod 700 \"\$HOME/.android\" && " +
                "echo $private | base64 -d > \"\$HOME/.android/adbkey\" && " +
                "echo $public | base64 -d > \"\$HOME/.android/adbkey.pub\" && " +
                "chmod 600 \"\$HOME/.android/adbkey\" && echo vyzorix-key-ok"
        val installed = run(context, listOf("sh", "-c", script), KEY_TIMEOUT_MS)
        if (!installed.ok || !installed.output.contains("vyzorix-key-ok")) {
            error("could not install the adb key: " + tail(installed.output))
        }
    }

    private fun connect(
        context: Context,
        discovered: Discovered,
    ): String {
        val chosen =
            discovered.connect ?: discovered.host.ifEmpty {
                error("no wireless-debugging service found")
            }
        val target = if (chosen.contains(":")) chosen else "$chosen:5555"
        val connected = run(context, connectArgv(target), CONNECT_TIMEOUT_MS)
        if (!connected.ok) {
            error("adb connect failed: ${tail(connected.output)}")
        }

        return target
    }

    private fun verify(
        context: Context,
        serial: String,
    ) {
        val verified =
            run(context, shellArgv(serial, "echo vyzorix-shell-ok"), VERIFY_TIMEOUT_MS)
        if (!verified.ok || !verified.output.contains("vyzorix-shell-ok")) {
            error("adb shell did not answer: ${tail(verified.output)}")
        }
    }

    /** `adb mdns services`, printed by the client itself. */
    private fun mdnsArgv(): List<String> =
        listOf(
            ADB_ENV,
            "LD_LIBRARY_PATH=${AdbShellInstaller.ADB_LIB_IN_CONTAINER}",
            AdbShellInstaller.ADB_BIN_IN_CONTAINER,
            "mdns",
            "services",
        )

    private fun pairArgv(
        hostPort: String,
        code: String,
    ): List<String> = listOf(AdbShellInstaller.ADB_IN_CONTAINER, "pair", hostPort, code)

    private fun connectArgv(hostPort: String): List<String> =
        listOf(AdbShellInstaller.ADB_IN_CONTAINER, "connect", hostPort)

    private fun shellArgv(
        serial: String,
        command: String,
    ): List<String> =
        listOf(
            ADB_ENV,
            "LD_LIBRARY_PATH=${AdbShellInstaller.ADB_LIB_IN_CONTAINER}",
            AdbShellInstaller.ADB_BIN_IN_CONTAINER,
            "-s",
            serial,
            "shell",
            command,
        )

    /**
     * The `host:port` of the first mDNS line advertising [service], or null.
     *
     * `adb mdns services` prints one service per line: name, type, then the
     * `ip:port`. The port is what the Settings dialog shows but no API exposes.
     */
    private fun hostPort(
        output: String,
        service: String,
    ): String? =
        output
            .lineSequence()
            .filter { it.contains(service) }
            .map { line -> lastToken(line) }
            .firstOrNull { it.contains(":") }

    private fun lastToken(line: String): String {
        val parts = line.trim().split(Regex("\\s+"))

        return parts.lastOrNull().orEmpty()
    }

    private fun run(
        context: Context,
        argv: List<String>,
        timeoutMs: Long,
    ): ExecResult {
        val runner = exec ?: PtyContainerExec(context)
        return runner.run(argv, timeoutMs)
    }

    private fun tail(output: String): String {
        val lines = output.trim().lines().takeLast(ERROR_TAIL_LINES)

        return lines.joinToString(" / ").take(ERROR_TAIL_CHARS)
    }

    private fun installAdb(context: Context): Boolean {
        val config = ContainerConfig.get()

        return AdbShellInstaller(
            context = context,
            download = config?.open,
            baseUrl = config?.baseUrl.orEmpty(),
            abi = config?.bundledAbi.orEmpty(),
            sha256 = config?.adbSha256.orEmpty(),
        ).ensureInstalled()
    }

    private fun statusFile(context: Context): File = File(context.filesDir, STATUS_FILE)

    private fun read(file: File): Status {
        val text = runCatching { file.readText() }.getOrNull()
        if (text.isNullOrBlank()) return Status(State.IDLE, "", emptyList(), "", 0, "", "")

        val json =
            runCatching { JSONObject(text) }.getOrNull()
                ?: return Status(State.IDLE, "", emptyList(), "", 0, "", "")
        val state = State.entries.firstOrNull { it.wire == json.optString("state") } ?: State.IDLE
        val doneJson = json.optJSONArray("done") ?: JSONArray()

        return Status(
            state = state,
            step = json.optString("step"),
            done = (0 until doneJson.length()).map { doneJson.optString(it) },
            error = json.optString("error"),
            updatedAt = json.optLong("updatedAt"),
            host = json.optString("host"),
            serial = json.optString("serial"),
        )
    }

    private fun write(
        context: Context,
        status: Status,
    ): Status {
        val file = statusFile(context)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            file.parentFile?.mkdirs()
            tmp.writeText(status.toJson().toString(2))
            check(tmp.renameTo(file)) { "could not replace ${file.absolutePath}" }
        }

        return status
    }

    private const val STATUS_FILE = "runtime/adb-shell.json"
    private const val ADB_ENV = "/usr/bin/env"
    private const val MDNS_TIMEOUT_MS = 30_000L
    private const val PAIR_TIMEOUT_MS = 90_000L
    private const val CONNECT_TIMEOUT_MS = 30_000L
    private const val VERIFY_TIMEOUT_MS = 30_000L
    private const val DISABLE_TIMEOUT_MS = 15_000L
    private const val ERROR_TAIL_CHARS = 300
    private const val ERROR_TAIL_LINES = 3

    /** Tier hint values, matching the server's `TierFromInt`. */
    const val TIER_UNROOTED = 1
    const val TIER_SHELL = 2
}
