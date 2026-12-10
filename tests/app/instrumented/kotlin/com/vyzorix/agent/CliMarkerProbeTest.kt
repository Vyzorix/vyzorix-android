package com.vyzorix.agent

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vyzorix.container.ProotLauncher
import com.vyzorix.container.VyzorixCliInstaller
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CliMarkerProbeTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun probe() {
        val installer =
            VyzorixCliInstaller(
                context = context,
                download = null,
                baseUrl = "",
                abi = BuildConfig.ROOTFS_ABI,
                expectedSha256 = BuildConfig.VYZORIX_CLI_SHA256,
            )

        println(
            "CLI_PROBE expected=[${installer.expectedMarker()}] " +
                "installed=[${installer.installedMarker()}] " +
                "hasSupervisor=${ProotLauncher.hasSupervisor(context)} " +
                "abi=[${BuildConfig.ROOTFS_ABI}] sha=[${BuildConfig.VYZORIX_CLI_SHA256}]",
        )
    }
}
