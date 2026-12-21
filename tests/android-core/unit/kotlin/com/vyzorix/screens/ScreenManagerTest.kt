@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.screens

import com.vyzorix.bridge.apis.normalizeComponent
import com.vyzorix.container.ExecResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The screen state machine, without a device.
 *
 * The mechanism is a sequence of shell commands, so the fake records the exact
 * argv. That is the part a reviewer can check against `adb shell` help text; the
 * device suite is what proves the OEM accepts it.
 */
class ScreenManagerTest {

    private class FakeShell(
        var tier: Int = 2,
    ) : ScreenShell {
        val commands = mutableListOf<List<String>>()
        var overlay = ""
        var displayDump = ""
        var launchOutput = "Starting: Intent { cmp=com.example/com.example.Main }"
        var launchExit = 0
        var resolveOutput =
            "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1\n" +
                "com.example/com.example.Main"

        override fun exec(
            command: List<String>,
            timeoutMs: Long,
        ): ExecResult {
            commands += command

            return when {
                command.take(
                    4,
                ) ==
                    listOf(
                        "settings",
                        "get",
                        "global",
                        "overlay_display_devices",
                    )
                -> ExecResult(0, overlay)
                command.take(
                    4,
                ) == listOf("settings", "put", "global", "overlay_display_devices") -> {
                    overlay = command[4]

                    ExecResult(0, "")
                }
                command.take(
                    4,
                ) == listOf("settings", "delete", "global", "overlay_display_devices") -> {
                    overlay = ""

                    ExecResult(0, "")
                }
                command.take(2) == listOf("dumpsys", "display") -> ExecResult(0, displayDump)
                command.take(2) == listOf("cmd", "package") -> ExecResult(0, resolveOutput)
                command.firstOrNull() == "am" -> ExecResult(launchExit, launchOutput)
                else -> ExecResult(0, "")
            }
        }
    }

    private class FakeStreamer : ScreenStreamer {
        val started = mutableListOf<List<String>>()
        var closed = 0

        override fun start(
            command: List<String>,
            onBytes: (ByteArray) -> Unit,
            onExit: (Int) -> Unit,
        ): ScreenStream {
            started += command

            return object : ScreenStream {
                override fun close() {
                    closed++
                }
            }
        }
    }

    private fun dump(vararg ids: Int): String =
        buildString {
            appendLine("Display Devices:")
            appendLine("  DisplayDeviceInfo{\"Overlay #1\": uniqueId=\"overlay:1\", 720 x 1280}")
            for (id in ids) {
                appendLine("Display [$id]:")
                appendLine("  mDisplayId=$id")
                appendLine("  mDisplayInfo=DisplayInfo{... \"Overlay #1\" ...}")
            }
            appendLine("Display [0]:")
            appendLine("  mDisplayId=0")
            appendLine("  mDisplayInfo=DisplayInfo{... \"Built-in Screen\" ...}")
        }

    private fun manager(
        shell: FakeShell,
        streamer: FakeStreamer,
        tier: Int = 2,
        max: Int = 2,
    ): ScreenManager =
        ScreenManager(
            shell = shell,
            streamer = streamer,
            tierProvider = { tier },
            maxScreens = max,
        )

    @Test
    fun `parses dumpsys display overlay ids`() {
        val ids = ScreenManager.parseOverlayDisplayIds(dump(17, 21))

        assertEquals(listOf(17, 21), ids)
    }

    @Test
    fun `parses cmd display get-displays shape`() {
        val output =
            """
            Display Id: 21
              Unique Id: overlay:2
            Display Id: 0
              Unique Id: local:0
            """.trimIndent()

        assertEquals(listOf(21), ScreenManager.parseOverlayDisplayIds(output))
    }

    @Test
    fun `parses the live cmd display get-displays one-line shape`() {
        // Captured from an API 33 emulator: the id and the uniqueId are on one line,
        // which is why the block-order parser alone missed them.
        val output =
            listOf(
                """  Display id 0: DisplayInfo{"Built-in Screen", displayId 0", displayGroupId 0, FLAG_SECURE, uniqueId "local:123", app 1080 x 1857}""",
                """  Display id 2: DisplayInfo{"Overlay #1", displayId 2", displayGroupId 0, FLAG_PRESENTATION, uniqueId "overlay:1", app 720 x 1280}""",
                """  Display id 3: DisplayInfo{"Overlay #2", displayId 3", displayGroupId 0, FLAG_PRESENTATION, uniqueId "overlay:2", app 720 x 1280}""",
            ).joinToString("\n")

        assertEquals(listOf(2, 3), ScreenManager.parseCmdDisplayIds(output))
    }

    @Test
    fun `create sets the overlay once, launches on the display and starts h264`() {
        val shell = FakeShell().apply { displayDump = dump(17) }
        val streamer = FakeStreamer()
        val screens = manager(shell, streamer)

        val screen =
            screens.create(
                "s1",
                "com.example",
                "com.example/com.example.Main",
                720,
                1280,
                320,
            )

        assertEquals(17, screen.displayId)
        assertTrue(
            shell.commands.any {
                it.take(4) ==
                    listOf("settings", "put", "global", "overlay_display_devices")
            },
        )
        val put =
            shell.commands.first {
                it.take(4) ==
                    listOf("settings", "put", "global", "overlay_display_devices")
            }
        assertEquals("720x1280/320;720x1280/320", put[4])

        val launch = shell.commands.first { it.firstOrNull() == "am" }
        assertEquals(
            listOf(
                "am",
                "start-activity",
                "-S",
                "--display",
                "17",
                "--windowingMode",
                "1",
                "-n",
                "com.example/com.example.Main",
            ),
            launch,
        )

        assertEquals(1, streamer.started.size)
        assertEquals(
            listOf(
                "screenrecord",
                "--output-format=h264",
                "--display-id",
                "17",
                "--time-limit",
                "170",
                "-",
            ),
            streamer.started.first(),
        )
        assertEquals(1, screens.list().size)
    }

    @Test
    fun `launchPrimary carries an arbitrary intent's arguments`() {
        val shell = FakeShell()
        val screens = manager(shell, FakeStreamer())

        screens.launchPrimary(
            "com.example/com.example.Main",
            forceStop = true,
            intent =
                LaunchIntent(
                    action = "android.intent.action.VIEW",
                    categories = listOf("android.intent.category.BROWSABLE"),
                    data = "https://example.com/item/1",
                    extras =
                        listOf(
                            IntentExtra("id", IntentExtra.Type.INT, "42"),
                            IntentExtra("flag", IntentExtra.Type.BOOL, "true"),
                            IntentExtra("ref", IntentExtra.Type.URI, "https://example.com"),
                        ),
                    flags = 0x10000000,
                ),
        )

        assertEquals(
            listOf(
                "am",
                "start-activity",
                "-S",
                "-a",
                "android.intent.action.VIEW",
                "-c",
                "android.intent.category.BROWSABLE",
                "-d",
                "https://example.com/item/1",
                "-f",
                "268435456",
                "--ei",
                "id",
                "42",
                "--ez",
                "flag",
                "true",
                "--eu",
                "ref",
                "https://example.com",
                "-n",
                "com.example/com.example.Main",
            ),
            shell.commands.last(),
        )
    }

    @Test
    fun `a plain launch is unchanged by the intent argument`() {
        val shell = FakeShell()
        val screens = manager(shell, FakeStreamer())

        screens.launchPrimary("com.example/com.example.Main")

        assertEquals(
            listOf("am", "start-activity", "-n", "com.example/com.example.Main"),
            shell.commands.last(),
        )
    }

    @Test
    fun `a second screen does not rewrite the overlay setting`() {
        val shell = FakeShell().apply { displayDump = dump(17, 21) }
        val streamer = FakeStreamer()
        val screens = manager(shell, streamer)

        screens.create("s1", "com.example", "com.example/com.example.Main", 720, 1280, 320)
        screens.create("s2", "com.example", "com.example/com.example.Main", 720, 1280, 320)

        val puts =
            shell.commands.count {
                it.take(4) ==
                    listOf("settings", "put", "global", "overlay_display_devices")
            }
        assertEquals(1, puts)
        assertEquals(listOf(17, 21), screens.list().map { it.displayId }.sorted())
    }

    @Test
    fun `tier 1 refuses a screen rather than pretending`() {
        val screens = manager(FakeShell(), FakeStreamer(), tier = 1)

        try {
            screens.create("s1", "com.example", "com.example/com.example.Main", 720, 1280, 320)
            fail("expected a tier refusal")
        } catch (e: ScreenException) {
            assertEquals(ScreenErrors.TIER_REQUIRED, e.code)
        }
    }

    @Test
    fun `the per-device cap is enforced`() {
        val shell = FakeShell().apply { displayDump = dump(17, 21) }
        val screens = manager(shell, FakeStreamer(), max = 1)

        screens.create("s1", "com.example", "com.example/com.example.Main", 720, 1280, 320)
        try {
            screens.create("s2", "com.example", "com.example/com.example.Main", 720, 1280, 320)
            fail("expected a screen limit")
        } catch (e: ScreenException) {
            assertEquals(ScreenErrors.SCREEN_LIMIT, e.code)
        }
    }

    @Test
    fun `destroy closes the stream and restores the previous overlay`() {
        val shell =
            FakeShell().apply {
                overlay = "1024x768/160"
                displayDump = dump(17)
            }
        val streamer = FakeStreamer()
        val screens = manager(shell, streamer)

        screens.create("s1", "com.example", "com.example/com.example.Main", 720, 1280, 320)
        assertTrue(screens.destroy("s1"))
        assertFalse(screens.destroy("s1"))

        assertEquals(1, streamer.closed)
        val restore =
            shell.commands.last {
                it.take(4) ==
                    listOf("settings", "put", "global", "overlay_display_devices")
            }
        assertEquals("1024x768/160", restore[4])
    }

    @Test
    fun `input maps normalized coordinates to display pixels`() {
        val shell = FakeShell().apply { displayDump = dump(17) }
        val screens = manager(shell, FakeStreamer())

        screens.create("s1", "com.example", "com.example/com.example.Main", 720, 1280, 320)
        screens.input("s1", "tap", x = 0.5, y = 0.5)

        val tap = shell.commands.last { it.firstOrNull() == "input" }
        assertEquals(listOf("input", "-d", "17", "tap", "359", "639"), tap)
    }

    @Test
    fun `an empty activity resolves through cmd package`() {
        val shell = FakeShell().apply { displayDump = dump(17) }
        val screens = manager(shell, FakeStreamer())

        val screen = screens.create("s1", "com.example", "", 720, 1280, 320)

        assertEquals("com.example/com.example.Main", screen.activity)
        assertTrue(shell.commands.any { it.take(2) == listOf("cmd", "package") })
    }

    @Test
    fun `component normalization accepts every activity spelling`() {
        assertEquals("pkg/pkg.Main", normalizeComponent("pkg", ".Main"))
        assertEquals("pkg/Main", normalizeComponent("pkg", "Main"))
        assertEquals("pkg/pkg.Main", normalizeComponent("pkg", "pkg/.Main"))
        assertEquals("pkg/pkg.Main", normalizeComponent("pkg", "pkg/pkg.Main"))
    }
}
