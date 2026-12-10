package com.vyzorix.screens

import android.content.Context
import android.util.Log
import com.vyzorix.container.ProotLauncher
import com.vyzorix.container.PtyContainerExec
import com.vyzorix.container.containerCommandArgs
import com.vyzorix.container.runtime.AdbShellProvisioner
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * The app's client for the `app_process` screen helper.
 *
 * The helper is the only capture path that works: `screenrecord` and `screencap`
 * accept only *physical* display ids, and a per-screen display is virtual. This
 * class pushes the bundled dex, starts it as shell (tier 2) or root (tier 3), and
 * speaks the helper's protocol over loopback.
 *
 * Protocol: newline-delimited JSON down, length-prefixed binary frames up
 * (`[4B length][1B type][payload]`), where type 2 is video and type 3 is the
 * codec config.
 */
class HelperClient(
    private val context: Context,
    private val tier: Int,
    private val containerExec: com.vyzorix.container.ContainerExec = PtyContainerExec(context),
) {
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var process: Process? = null
    private val running = AtomicBoolean(false)
    private val responses = LinkedBlockingQueue<JSONObject>()
    private val key = HelperSeal.newKey()
    private val port = 18_000 + SecureRandom().nextInt(2_000)

    @Volatile
    var onVideo: (screenId: String, bytes: ByteArray) -> Unit = { _, _ -> }

    @Volatile
    var onConfig: (screenId: String, csd0: ByteArray, csd1: ByteArray) -> Unit = { _, _, _ -> }

    @Volatile
    var onError: (screenId: String, code: String, detail: String) -> Unit = { _, _, _ -> }

    fun isReady(): Boolean = socket?.isConnected == true

    /**
     * Starts the helper if it is not already running. Returns false when the tier
     * cannot run it.
     */
    fun ensureStarted(): Boolean {
        if (isReady()) return true
        if (tier < ScreenManager.TIER_SHELL) {
            Log.w(TAG, "helper: tier $tier is below shell")

            return false
        }
        val state = AdbShellProvisioner.status(context).state
        if (tier == ScreenManager.TIER_SHELL && state != AdbShellProvisioner.State.READY) {
            Log.w(TAG, "helper: adb shell is not ready ($state)")

            return false
        }

        installJar() ?: run {
            Log.w(TAG, "helper: the asset could not be extracted")

            return false
        }
        writeKeyFile()
        if (!push()) {
            Log.w(TAG, "helper: the jar/key push failed")

            return false
        }

        val started =
            if (tier >= ScreenManager.TIER_ROOTED) {
                startRoot()
            } else {
                startAdb()
            }
        if (!started) {
            Log.w(TAG, "helper: the process could not be started")

            return false
        }

        val connected = connect()
        if (!connected) Log.w(TAG, "helper: no connection on 127.0.0.1:$port")

        return connected
    }

    fun create(
        screenId: String,
        width: Int,
        height: Int,
        dpi: Int,
    ): Int {
        val reply =
            request(
                JSONObject()
                    .put("cmd", "create")
                    .put("screenId", screenId)
                    .put("width", width)
                    .put("height", height)
                    .put("dpi", dpi),
            )
        if (!reply.optBoolean("ok")) {
            throw ScreenException(ScreenErrors.DISPLAY_UNAVAILABLE, reply.optString("error"))
        }

        return reply.optInt("displayId")
    }

    fun launch(
        screenId: String,
        component: String,
    ) {
        val reply =
            request(
                JSONObject()
                    .put("cmd", "launch")
                    .put("screenId", screenId)
                    .put("component", component),
            )
        if (!reply.optBoolean("ok")) {
            throw ScreenException(ScreenErrors.LAUNCH_FAILED, reply.optString("error"))
        }
    }

    fun input(
        screenId: String,
        action: String,
        x: Double,
        y: Double,
        x2: Double,
        y2: Double,
    ) {
        request(
            JSONObject()
                .put("cmd", "input")
                .put("screenId", screenId)
                .put("action", action)
                .put("x", x)
                .put("y", y)
                .put("x2", x2)
                .put("y2", y2),
        )
    }

    fun destroy(screenId: String) {
        runCatching { request(JSONObject().put("cmd", "destroy").put("screenId", screenId)) }
    }

    fun close() {
        running.set(false)
        runCatching { socket?.close() }
        runCatching { process?.destroy() }
        socket = null
        output = null
        process = null
    }

    // ---- transport --------------------------------------------------------

    private fun request(command: JSONObject): JSONObject {
        val out =
            output
                ?: throw ScreenException(
                    ScreenErrors.SCREENS_UNAVAILABLE,
                    "the helper is not connected",
                )
        val plaintext =
            byteArrayOf(TYPE_JSON.toByte()) + command.toString().toByteArray(Charsets.UTF_8)
        val envelope = HelperSeal.seal(key, plaintext)
        synchronized(this) {
            out.write(lengthPrefix(envelope.size))
            out.write(envelope)
            out.flush()
        }

        val reply =
            responses.poll(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                ?: throw ScreenException(
                    ScreenErrors.SCREENS_UNAVAILABLE,
                    "the helper did not answer",
                )

        return reply
    }

    private fun lengthPrefix(length: Int): ByteArray =
        byteArrayOf(
            ((length ushr 24) and 0xFF).toByte(),
            ((length ushr 16) and 0xFF).toByte(),
            ((length ushr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte(),
        )

    private fun connect(): Boolean {
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            try {
                val client = Socket()
                client.connect(
                    java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                    1_000,
                )
                socket = client
                output = BufferedOutputStream(client.getOutputStream())
                running.set(true)
                thread(
                    isDaemon = true,
                    name = "vyzorix-helper-reader",
                ) { readLoop(client.getInputStream()) }
                val hello = request(JSONObject().put("cmd", "hello"))
                if (hello.optBoolean("ok")) return true
                close()

                return false
            } catch (_: Exception) {
                Thread.sleep(250)
            }
        }

        return false
    }

    private fun readLoop(input: InputStream) {
        try {
            BufferedInputStream(input).use { stream ->
                val header = ByteArray(4)
                while (running.get()) {
                    if (!readFully(stream, header)) return
                    val length =
                        ((header[0].toInt() and 0xFF) shl 24) or
                            ((header[1].toInt() and 0xFF) shl 16) or
                            ((header[2].toInt() and 0xFF) shl 8) or
                            (header[3].toInt() and 0xFF)
                    if (length <= 0 || length > MAX_FRAME) return
                    val body = ByteArray(length)
                    if (!readFully(stream, body)) return
                    val plaintext = HelperSeal.open(key, body) ?: return
                    when (plaintext[0].toInt()) {
                        TYPE_JSON ->
                            responses.offer(
                                JSONObject(
                                    String(plaintext, 1, plaintext.size - 1, Charsets.UTF_8),
                                ),
                            )
                        TYPE_VIDEO -> {
                            val idLength = plaintext[1].toInt() and 0xFF
                            val id = String(plaintext, 2, idLength, Charsets.UTF_8)
                            onVideo(id, plaintext.copyOfRange(2 + idLength, plaintext.size))
                        }
                        TYPE_CONFIG -> {
                            val idLength = plaintext[1].toInt() and 0xFF
                            val id = String(plaintext, 2, idLength, Charsets.UTF_8)
                            var p = 2 + idLength
                            val aLength =
                                ((plaintext[p].toInt() and 0xFF) shl 8) or
                                    (plaintext[p + 1].toInt() and 0xFF)
                            p += 2
                            val csd0 = plaintext.copyOfRange(p, p + aLength)
                            p += aLength
                            val bLength =
                                ((plaintext[p].toInt() and 0xFF) shl 8) or
                                    (plaintext[p + 1].toInt() and 0xFF)
                            p += 2
                            val csd1 = plaintext.copyOfRange(p, p + bLength)
                            onConfig(id, csd0, csd1)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            onError("", ScreenErrors.SCREENS_UNAVAILABLE, "the helper connection ended")
        }
    }

    private fun readFully(
        input: InputStream,
        buffer: ByteArray,
    ): Boolean {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) return false
            read += n
        }

        return true
    }

    // ---- process ----------------------------------------------------------

    private fun installJar(): File? {
        val jar = File(ProotLauncher.overlay(context), "opt/vyzorix-screens/vyzorix-screens.jar")
        jar.parentFile?.mkdirs()

        // Always refresh: the APK's asset is the authority, and a stale jar after an
        // update would run the previous protocol.
        return runCatching {
            context.assets.open(ASSET).use { input ->
                jar.outputStream().use { output -> input.copyTo(output) }
            }
            jar
        }.getOrNull()
    }

    /** Writes the key to the app-private overlay; the container sees it at /opt. */
    private fun writeKeyFile() {
        val file = File(ProotLauncher.overlay(context), "opt/vyzorix-screens/key")
        file.parentFile?.mkdirs()
        file.writeText("key=" + HelperSeal.hex(key))
    }

    private fun push(): Boolean {
        // Each proot invocation gets its own adb server, so the connect must run in
        // the same shell as the push or the server has no device.
        val command =
            "export ADB_TMPDIR=$CONTAINER_TMP; mkdir -p $CONTAINER_TMP; " +
                "export LD_LIBRARY_PATH=$ADB_LIB; $ADB_BIN connect ${serial()} >/dev/null 2>&1; " +
                "$ADB_BIN push $CONTAINER_JAR $REMOTE_JAR; " +
                "$ADB_BIN push $CONTAINER_KEY_FILE $REMOTE_KEY_FILE"
        val result = containerExec.run(listOf("sh", "-c", command), 60_000)
        if (!result.ok) Log.w(TAG, "helper push: ${result.output.takeLast(600)}")

        return result.ok
    }

    private fun startAdb(): Boolean {
        val device = serial()
        val shell =
            buildString {
                append("export ADB_TMPDIR=")
                append(CONTAINER_TMP)
                append("; mkdir -p ")
                append(CONTAINER_TMP)
                append("; export LD_LIBRARY_PATH=")
                append(ADB_LIB)
                append("; ")
                append(ADB_BIN)
                append(" connect ")
                append(device)
                append(" >/dev/null 2>&1; ")
                append(ADB_BIN)
                if (device.isNotEmpty()) {
                    append(" -s ")
                    append(device)
                }
                append(" shell CLASSPATH=")
                append(REMOTE_JAR)
                append(" app_process /system/bin ")
                append(MAIN_CLASS)
                append(" --port ")
                append(port)
                append(" --key-file ")
                append(REMOTE_KEY_FILE)
            }

        return startProcess(
            containerCommandArgs(context, listOf("sh", "-c", shell)),
            ProotLauncher.prootEnv(context),
        )
    }

    private fun serial(): String =
        runCatching { AdbShellProvisioner.status(context).serial }.getOrDefault("")

    private fun startRoot(): Boolean {
        val command =
            "CLASSPATH=$REMOTE_JAR app_process /system/bin $MAIN_CLASS" +
                " --port $port --key-file $CONTAINER_KEY_FILE"

        return startProcess(listOf(RootProbe.suBinary(), "-c", command))
    }

    private fun startProcess(
        argv: List<String>,
        env: List<String> = emptyList(),
    ): Boolean =
        runCatching {
            val builder = ProcessBuilder(argv)
            for (entry in env) {
                val cut = entry.indexOf('=')
                if (cut >
                    0
                ) {
                    builder.environment()[entry.substring(0, cut)] = entry.substring(cut + 1)
                }
            }
            val child =
                builder
                    .redirectErrorStream(true)
                    .start()
            process = child
            // The key goes on stdin, never argv: /proc/<pid>/cmdline is readable more
            // widely than the helper's socket.
            runCatching {
                child.outputStream.write(
                    ("key=" + HelperSeal.hex(key) + "\n").toByteArray(Charsets.UTF_8),
                )
                child.outputStream.flush()
            }
            thread(isDaemon = true, name = "vyzorix-helper-log") {
                runCatching {
                    val text = child.inputStream.readBytes().toString(Charsets.UTF_8)
                    for (line in text.lineSequence()) {
                        if (line.isNotBlank()) {
                            Log.i(
                                TAG,
                                "helper: $line",
                            )
                        }
                    }
                }
            }
            true
        }.getOrDefault(false)

    companion object {
        private const val TAG = "VyzorixScreens"
        private const val ASSET = "screens/vyzorix-screens.jar"
        private const val CONTAINER_JAR = "/opt/vyzorix-screens/vyzorix-screens.jar"
        private const val CONTAINER_KEY_FILE = "/opt/vyzorix-screens/key"
        private const val REMOTE_KEY_FILE = "/data/local/tmp/vyzorix-screens.key"
        private const val CONTAINER_TMP = "/opt/vyzorix-screens/tmp"
        private const val ADB_BIN = "/usr/local/lib/vyzorix/adb/bin/adb"
        private const val ADB_LIB =
            "/usr/local/lib/vyzorix/adb/lib:/usr/local/lib/vyzorix/adb/bin"
        private const val REMOTE_JAR = "/data/local/tmp/vyzorix-screens.jar"
        private const val MAIN_CLASS = "com.vyzorix.screens.helper.Main"
        private const val TYPE_JSON = 1
        private const val TYPE_VIDEO = 2
        private const val TYPE_CONFIG = 3
        private const val MAX_FRAME = 4 * 1024 * 1024
        private const val REQUEST_TIMEOUT_MS = 60_000L
        private const val START_TIMEOUT_MS = 90_000L
    }
}
