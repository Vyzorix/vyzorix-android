package com.vyzorix.screens

import android.content.Context
import com.vyzorix.container.runtime.AdbShellProvisioner
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Owns the virtual screens: creation, launch, capture and input.
 *
 * ## Why the mechanism is shell-first
 *
 * A third-party app can create a *private* virtual display, but only its own
 * activities may live there. A public display and a foreign activity on it need
 * `CAPTURE_VIDEO_OUTPUT` and `INTERNAL_SYSTEM_WINDOW`, which are shell/root
 * permissions. So the mechanism is a sequence of shell commands, and the seam
 * ([ScreenShell], [ScreenStreamer]) is what makes the sequence testable without a
 * device.
 *
 * ## Mechanism A, and why it is a spike
 *
 * `overlay_display_devices` is a developer setting: global, capped at four,
 * OEM-dependent, and its display ids shift when the setting changes. This class
 * sets it **once** to [maxScreens] entries so a second screen does not recreate
 * the first, remembers the previous value, and restores it when the last screen
 * closes. The production path (a shell helper running `app_process`) replaces the
 * three private methods — `ensureOverlayDisplays`, `overlayDisplayIds`,
 * `startCapture` — without touching the state machine.
 *
 * ## The stream outlives one `screenrecord`
 *
 * `screenrecord` caps at 180 s. The capture loop restarts it while the screen is
 * live, so a user sees one continuous stream rather than a 3-minute cliff.
 */
class ScreenManager(
    private val shell: ScreenShell,
    private val streamer: ScreenStreamer,
    private val tierProvider: () -> Int,
    private val helper: HelperClient? = null,
    private val maxScreens: Int = DEFAULT_MAX_SCREENS,
    private val defaultWidth: Int = DEFAULT_WIDTH,
    private val defaultHeight: Int = DEFAULT_HEIGHT,
    private val defaultDpi: Int = DEFAULT_DPI,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Live(
        @Volatile var screen: Screen,
        @Volatile var stream: ScreenStream?,
        @Volatile var closing: Boolean = false,
        @Volatile var bytesSeen: Long = 0,
    )

    private val screens = ConcurrentHashMap<String, Live>()

    /** Where video bytes go. Set by the local WS relay when a console attaches. */
    @Volatile
    private var frameSink: (screenId: String, bytes: ByteArray) -> Unit = { _, _ -> }

    /** Where a dead stream is reported. */
    @Volatile
    private var errorSink: (screenId: String, code: String, detail: String) -> Unit = { _, _, _ -> }

    fun setFrameSink(sink: ((screenId: String, bytes: ByteArray) -> Unit)?) {
        frameSink = sink ?: { _, _ -> }
    }

    fun setErrorSink(sink: ((screenId: String, code: String, detail: String) -> Unit)?) {
        errorSink = sink ?: { _, _, _ -> }
    }

    init {
        helper?.onVideo = { screenId, bytes -> frameSink(screenId, bytes) }
        helper?.onError = { screenId, code, detail -> errorSink(screenId, code, detail) }
    }

    /** The value `overlay_display_devices` held before we touched it. */
    @Volatile
    private var previousOverlay: String? = null

    @Volatile
    private var overlayConfigured = false

    fun maxScreens(): Int = maxScreens

    fun tier(): Int = tierProvider()

    fun list(): List<Screen> = screens.values.map { it.screen }.sortedBy { it.createdAt }

    fun get(screenId: String): Screen? = screens[screenId]?.screen

    /**
     * Creates a display, launches [package] into it, and starts capture.
     *
     * The caller resolves the activity (the API handler owns `PackageManager`);
     * an empty [activity] asks the shell to resolve the launcher activity.
     */
    fun create(
        screenId: String,
        packageName: String,
        activity: String,
        width: Int,
        height: Int,
        dpi: Int,
        codec: String = CODEC_H264,
    ): Screen {
        if (tier() < TIER_SHELL) {
            throw ScreenException(
                ScreenErrors.TIER_REQUIRED,
                "virtual screens need tier 2 or higher",
            )
        }
        if (screens.size >= maxScreens) {
            throw ScreenException(
                ScreenErrors.SCREEN_LIMIT,
                "this device is already showing $maxScreens screens",
            )
        }
        if (screenId.isBlank()) {
            throw ScreenException(ScreenErrors.INVALID_ARGS, "screenId is required")
        }
        if (screens.containsKey(screenId)) {
            throw ScreenException(ScreenErrors.INVALID_ARGS, "screen $screenId already exists")
        }

        val w = width.coerceIn(MIN_DIMENSION, MAX_DIMENSION)
        val h = height.coerceIn(MIN_DIMENSION, MAX_DIMENSION)
        val density = dpi.coerceIn(MIN_DPI, MAX_DPI)

        // The helper is the production path: it is the only capture that works for a
        // virtual display. The overlay branch below remains for the unit test, which
        // exercises the command construction without a device.
        val activeHelper = helper?.takeIf { it.ensureStarted() }
        if (helper != null && activeHelper == null) {
            throw ScreenException(
                ScreenErrors.SCREENS_UNAVAILABLE,
                "the screen helper could not start" +
                    " (tier 2 needs Wireless Debugging; tier 3 needs root)",
            )
        }
        if (activeHelper != null) {
            val displayId = activeHelper.create(screenId, w, h, density)
            val component = activity.ifBlank { resolveLauncherActivity(packageName) }
            if (component.isBlank()) {
                activeHelper.destroy(screenId)

                throw ScreenException(
                    ScreenErrors.NO_LAUNCHER_ACTIVITY,
                    "$packageName has no launcher activity",
                )
            }
            activeHelper.launch(screenId, component)

            val screen =
                Screen(
                    screenId = screenId,
                    displayId = displayId,
                    width = w,
                    height = h,
                    dpi = density,
                    tier = tier(),
                    mechanism = "app_process",
                    packageName = packageName,
                    activity = component,
                    state = ScreenState.LIVE,
                    createdAt = now(),
                    codec = codec,
                )
            screens[screenId] = Live(screen, stream = null)

            return screen
        }

        ensureOverlayDisplays(w, h, density)

        val displayId =
            overlayDisplayIds().firstOrNull { id ->
                screens.values.none { it.screen.displayId == id }
            }
                ?: throw ScreenException(
                    ScreenErrors.DISPLAY_UNAVAILABLE,
                    "no free overlay display; the OEM may have refused it",
                )

        val component = launch(displayId, packageName, activity)

        val screen =
            Screen(
                screenId = screenId,
                displayId = displayId,
                width = w,
                height = h,
                dpi = density,
                tier = tier(),
                mechanism = "overlay",
                packageName = packageName,
                activity = component,
                state = ScreenState.LIVE,
                createdAt = now(),
                codec = codec,
            )
        val live = Live(screen, stream = null)
        screens[screenId] = live
        startCapture(live)

        return screen
    }

    /** Destroys a screen. Idempotent; false when it was already gone. */
    fun destroy(screenId: String): Boolean {
        val live = screens.remove(screenId) ?: return false
        live.closing = true
        live.stream?.close()
        live.stream = null
        if (live.screen.mechanism == "app_process") {
            helper?.destroy(screenId)
        } else if (screens.isEmpty()) {
            restoreOverlay()
        }

        return true
    }

    /** Destroys every screen and restores the device setting. */
    fun closeAll() {
        for (id in screens.keys.toList()) {
            destroy(id)
        }
        helper?.close()
    }

    /**
     * Injects one input event.
     *
     * Coordinates are normalized to 0..1, so the console does not need the display
     * geometry and a resize does not invalidate a gesture.
     */
    fun input(
        screenId: String,
        action: String,
        x: Double = 0.0,
        y: Double = 0.0,
        x2: Double = 0.0,
        y2: Double = 0.0,
        durationMs: Int = 300,
        keycode: Int = 0,
        text: String = "",
    ) {
        val live =
            screens[screenId]
                ?: throw ScreenException(ScreenErrors.NO_SUCH_SCREEN, "no screen $screenId")

        if (live.screen.mechanism == "app_process") {
            helper?.input(screenId, action, x, y, x2, y2)

            return
        }

        val w = live.screen.width
        val h = live.screen.height
        val px = (x.coerceIn(0.0, 1.0) * (w - 1)).toInt()
        val py = (y.coerceIn(0.0, 1.0) * (h - 1)).toInt()

        val command =
            when (action) {
                "tap" ->
                    listOf(
                        "input",
                        "-d",
                        live.screen.displayId.toString(),
                        "tap",
                        px.toString(),
                        py.toString(),
                    )
                "swipe" -> {
                    val ex = (x2.coerceIn(0.0, 1.0) * (w - 1)).toInt()
                    val ey = (y2.coerceIn(0.0, 1.0) * (h - 1)).toInt()
                    listOf(
                        "input",
                        "-d",
                        live.screen.displayId.toString(),
                        "swipe",
                        px.toString(),
                        py.toString(),
                        ex.toString(),
                        ey.toString(),
                        durationMs.toString(),
                    )
                }
                "key" ->
                    listOf(
                        "input",
                        "-d",
                        live.screen.displayId.toString(),
                        "keyevent",
                        keycode.toString(),
                    )
                "text" ->
                    listOf(
                        "input",
                        "-d",
                        live.screen.displayId.toString(),
                        "text",
                        text.replace(" ", "%s"),
                    )
                else -> throw ScreenException(
                    ScreenErrors.INVALID_ARGS,
                    "unknown input action '$action'",
                )
            }

        val result = shell.exec(command, 8_000)
        if (!result.ok) {
            throw ScreenException(
                ScreenErrors.LAUNCH_FAILED,
                result.output.ifBlank { "input failed" },
            )
        }
    }

    /**
     * Launches a component on the primary display. Tier 2/3 only.
     *
     * [intent] carries an optional action, categories, data, typed extras and
     * flags, so a deep link can be exercised rather than only the launcher entry
     * point. An empty intent is the plain launch, unchanged.
     */
    fun launchPrimary(
        component: String,
        forceStop: Boolean = false,
        intent: LaunchIntent = LaunchIntent(),
    ): String {
        if (tier() < TIER_SHELL) {
            throw ScreenException(
                ScreenErrors.TIER_REQUIRED,
                "launching from a headless agent needs tier 2 or higher",
            )
        }

        return runLaunch(
            buildList {
                add("am")
                add("start-activity")
                if (forceStop) add("-S")
                addAll(intent.amArgs())
                add("-n")
                add(component)
            },
        )
    }

    /** Launches a component into an existing screen. */
    fun launchOnDisplay(
        screenId: String,
        component: String,
        forceStop: Boolean = false,
        intent: LaunchIntent = LaunchIntent(),
    ): Screen {
        val live =
            screens[screenId]
                ?: throw ScreenException(ScreenErrors.NO_SUCH_SCREEN, "no screen $screenId")

        runLaunch(
            buildList {
                add("am")
                add("start-activity")
                if (forceStop) add("-S")
                add("--display")
                add(live.screen.displayId.toString())
                add("--windowingMode")
                add("1")
                addAll(intent.amArgs())
                add("-n")
                add(component)
            },
        )
        live.screen = live.screen.copy(activity = component)

        return live.screen
    }

    private fun runLaunch(command: List<String>): String {
        val result = shell.exec(command, 20_000)
        if (!result.ok ||
            result.output.contains("Error", ignoreCase = true) ||
            result.output.contains("Exception", ignoreCase = true)
        ) {
            throw ScreenException(
                classifyLaunchError(result.output),
                result.output.ifBlank { "launch failed" },
            )
        }

        return command.last()
    }

    // ---- mechanism A -------------------------------------------------------

    private fun ensureOverlayDisplays(
        width: Int,
        height: Int,
        dpi: Int,
    ) {
        if (overlayConfigured) return

        previousOverlay =
            runCatching {
                shell.exec(
                    listOf("settings", "get", "global", "overlay_display_devices"),
                    8_000,
                )
            }.getOrNull()
                ?.output
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "null" }

        val spec = (1..maxScreens).joinToString(";") { "${width}x$height/$dpi" }
        val result =
            shell.exec(
                listOf("settings", "put", "global", "overlay_display_devices", spec),
                10_000,
            )
        if (!result.ok) {
            throw ScreenException(
                ScreenErrors.DISPLAY_UNAVAILABLE,
                result.output.ifBlank {
                    "could not set overlay displays"
                },
            )
        }
        overlayConfigured = true
    }

    private fun restoreOverlay() {
        if (!overlayConfigured) return
        overlayConfigured = false

        val previous = previousOverlay
        previousOverlay = null
        if (previous.isNullOrEmpty()) {
            runCatching {
                shell.exec(
                    listOf("settings", "delete", "global", "overlay_display_devices"),
                    8_000,
                )
            }
        } else {
            runCatching {
                shell.exec(
                    listOf("settings", "put", "global", "overlay_display_devices", previous),
                    8_000,
                )
            }
        }
    }

    /** The display ids of the overlay displays, from `cmd display` (API 30+) or `dumpsys`. */
    internal fun overlayDisplayIds(): List<Int> {
        val cmd = shell.exec(listOf("cmd", "display", "get-displays"), 10_000)
        if (cmd.ok) {
            val ids = parseCmdDisplayIds(cmd.output)
            if (ids.isNotEmpty()) return ids
        }

        return parseOverlayDisplayIds(shell.exec(listOf("dumpsys", "display"), 10_000).output)
    }

    private fun launch(
        displayId: Int,
        packageName: String,
        activity: String,
    ): String {
        val component = activity.ifBlank { resolveLauncherActivity(packageName) }
        if (component.isBlank()) {
            throw ScreenException(
                ScreenErrors.NO_LAUNCHER_ACTIVITY,
                "$packageName has no launcher activity",
            )
        }

        val result =
            shell.exec(
                listOf(
                    "am",
                    "start-activity",
                    "-S",
                    "--display",
                    displayId.toString(),
                    "--windowingMode",
                    "1",
                    "-n",
                    component,
                ),
                20_000,
            )

        if (!result.ok ||
            result.output.contains("Error", ignoreCase = true) ||
            result.output.contains("Exception", ignoreCase = true)
        ) {
            throw ScreenException(
                classifyLaunchError(result.output),
                result.output.ifBlank { "launch failed" },
            )
        }

        return component
    }

    /** Resolves the package's launcher component via `cmd package resolve-activity`. */
    internal fun resolveLauncherActivity(packageName: String): String {
        val result =
            shell.exec(
                listOf(
                    "cmd",
                    "package",
                    "resolve-activity",
                    "--brief",
                    "-c",
                    "android.intent.category.LAUNCHER",
                    packageName,
                ),
                10_000,
            )
        if (!result.ok) return ""

        return result.output
            .lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains('/') && it.substringBefore('/').contains('.') }
            .orEmpty()
    }

    private fun startCapture(live: Live) {
        val displayId = live.screen.displayId
        val screenId = live.screen.screenId

        val stream =
            streamer.start(
                command =
                    listOf(
                        "screenrecord",
                        "--output-format=h264",
                        "--display-id",
                        displayId.toString(),
                        "--time-limit",
                        "170",
                        "-",
                    ),
                onBytes = { bytes ->
                    live.bytesSeen += bytes.size
                    frameSink(screenId, bytes)
                },
                onExit = { code ->
                    if (live.closing) {
                        // The screen was destroyed; nothing to restart.
                    } else if (live.bytesSeen == 0L && code != 0) {
                        live.screen = live.screen.copy(state = ScreenState.DEAD)
                        errorSink(
                            screenId,
                            "stream_failed",
                            "screenrecord exited with $code before producing frames",
                        )
                    } else {
                        // screenrecord's 180 s cap: restart while the screen is live.
                        thread(isDaemon = true) {
                            Thread.sleep(RESTART_DELAY_MS)
                            if (!live.closing && screens[screenId] === live) startCapture(live)
                        }
                    }
                },
            )
        live.stream = stream
    }

    private fun classifyLaunchError(output: String): String =
        when {
            output.contains(
                "Permission Denial",
                ignoreCase = true,
            ) -> ScreenErrors.PERMISSION_DENIED
            output.contains("not exported", ignoreCase = true) -> ScreenErrors.NOT_EXPORTED
            output.contains("does not exist", ignoreCase = true) ||
                output.contains(
                    "Unable to find",
                    ignoreCase = true,
                ) -> ScreenErrors.NO_LAUNCHER_ACTIVITY
            output.contains("disabled", ignoreCase = true) -> ScreenErrors.COMPONENT_DISABLED
            else -> ScreenErrors.LAUNCH_FAILED
        }

    companion object {
        const val TIER_UNROOTED = 1
        const val TIER_SHELL = 2
        const val TIER_ROOTED = 3

        const val CODEC_H264 = "h264"
        const val CODEC_JPEG = "jpeg"

        const val DEFAULT_MAX_SCREENS = 2
        const val DEFAULT_WIDTH = 720
        const val DEFAULT_HEIGHT = 1280
        const val DEFAULT_DPI = 320

        private const val MIN_DIMENSION = 240
        private const val MAX_DIMENSION = 2400
        private const val MIN_DPI = 120
        private const val MAX_DPI = 640
        private const val RESTART_DELAY_MS = 250L

        /**
         * The overlay ids in `cmd display get-displays` output.
         *
         * One display per line: `Display id 2: DisplayInfo{"Overlay #1", ... uniqueId
         * "overlay:1", ...}`. This is the primary parser because the id and the
         * overlay marker are on the same line; `dumpsys display` separates them into
         * different blocks, which made the block-order parser miss them on a real
         * API 33 device.
         */
        internal fun parseCmdDisplayIds(output: String): List<Int> =
            output
                .lineSequence()
                .mapNotNull { line ->
                    val id = Regex("""Display id (\d+):""").find(line) ?: return@mapNotNull null
                    val overlay =
                        line.contains("uniqueId \"overlay:") || line.contains("\"Overlay #")
                    if (overlay) id.groupValues[1].toIntOrNull() else null
                }.distinct()
                .sorted()
                .toList()

        /**
         * The overlay display ids in a `dumpsys display` (or `cmd display
         * get-displays`) dump.
         *
         * Two shapes are handled because the two commands print differently and an
         * OEM may ship either: the `Display [17]` / `mDisplayId=17` block, and the
         * `Display Id: 17` / `Unique Id: overlay:1` pair. A display counts as an
         * overlay when its block names one.
         */
        internal fun parseOverlayDisplayIds(output: String): List<Int> {
            val ids = linkedSetOf<Int>()
            var current: Int? = null
            val idLine = Regex("""(?:Display \[|Display id |mDisplayId=|Display Id:\s*)(\d+)""")
            for (line in output.lineSequence()) {
                idLine.find(line)?.let { current = it.groupValues[1].toIntOrNull() }
                val overlay =
                    line.contains("Overlay #", ignoreCase = true) ||
                        line.contains("uniqueId=\"overlay:", ignoreCase = true) ||
                        line.contains("mUniqueId=overlay:", ignoreCase = true) ||
                        line.contains("Unique Id: overlay:", ignoreCase = true)
                if (overlay) current?.let { ids += it }
            }

            return ids.sorted()
        }
    }
}

/** The process-wide manager, built once per app process. */
object ScreenManagerHolder {
    @Volatile
    private var instance: ScreenManager? = null

    fun forContext(context: Context): ScreenManager {
        instance?.let { return it }

        return synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }
    }

    private fun build(context: Context): ScreenManager {
        val rooted = RootProbe.isRooted()
        val tier = if (rooted) ScreenManager.TIER_ROOTED else AdbShellProvisioner.tierHint(context)

        return ScreenManager(
            shell = if (rooted) RootScreenShell() else AdbScreenShell(context),
            streamer = if (rooted) RootScreenStreamer() else AdbScreenStreamer(context),
            tierProvider = {
                if (rooted) {
                    ScreenManager.TIER_ROOTED
                } else {
                    AdbShellProvisioner
                        .tierHint(
                            context,
                        )
                }
            },
            maxScreens = if (tier >= ScreenManager.TIER_ROOTED) 4 else 2,
            helper = HelperClient(context, tier),
        )
    }
}
