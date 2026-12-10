package com.vyzorix.agent

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vyzorix.container.ProotLauncher
import com.vyzorix.screens.ScreenManager
import com.vyzorix.screens.ScreenManagerHolder
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole screens path on a real device: the app's `ScreenManager` starts the
 * `app_process` helper through the container's adb, the helper creates a virtual
 * display, launches Settings into it, and H.264 frames come back.
 *
 * This is the test that proves the product path rather than the host adb spike:
 * `PtyContainerExec` (proot env) -> container `adb` -> `/data/local/tmp` helper ->
 * `MediaCodec`.
 */
@RunWith(AndroidJUnit4::class)
class ScreenHelperLiveTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 120_000)
    fun screenCreateStreamsH264() {
        assumeTrue("the container is not built in this job", !containerDeclaredAbsent())

        val manager = ScreenManagerHolder.forContext(context)
        assumeTrue(
            "a screen needs tier 2 (shell) or tier 3 (root)",
            manager.tier() >= ScreenManager.TIER_SHELL,
        )
        // The helper is started through the container's adb. Without the container
        // the start blocks on a socket that will never answer, which hangs the whole
        // instrumentation run instead of failing this one test.
        assumeTrue("the container must be ready", ProotLauncher.isReady(context))

        val frames = AtomicInteger()
        manager.setFrameSink { _, bytes -> if (bytes.isNotEmpty()) frames.incrementAndGet() }

        try {
            manager.create(
                screenId = "live1",
                packageName = "com.android.settings",
                activity = "com.android.settings/com.android.settings.Settings",
                width = 720,
                height = 1280,
                dpi = 320,
            )

            val deadline = System.currentTimeMillis() + 45_000
            while (System.currentTimeMillis() < deadline && frames.get() < 3) {
                Thread.sleep(500)
            }

            assertTrue(
                "expected H.264 frames from the helper, got ${frames.get()}",
                frames.get() >= 3,
            )
        } finally {
            manager.destroy("live1")
        }
    }
}
