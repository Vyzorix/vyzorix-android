package com.vyzorix.bridge.apis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiCatalogue
import com.vyzorix.bridge.SessionTokenRegistry
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * `bugreport` with and without the device shell.
 *
 * The interesting behaviour is the branch, not the bytes: with the tier the API runs
 * `dumpstate` there and queues the archive it produced, and without it the answer is the
 * honest refusal rather than an empty success. A fake tier is the only way to test the
 * first branch — pairing a real device is a person's one-time action.
 */
@RunWith(RobolectricTestRunner::class)
class BugreportApiShellTierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun call(vararg args: Pair<String, String>) =
        ApiCatalogue.handlers.getValue("bugreport").handle(
            ApiCall(
                context,
                SessionTokenRegistry().issue(
                    "t",
                    "d",
                    "o",
                    apiAllowlist = ApiCatalogue.names.toSet(),
                ),
                args.toMap(),
            ),
        )

    private fun json(outcome: com.vyzorix.bridge.ApiOutcome): JSONObject {
        assertTrue("unexpected error: ${outcome.error?.detail}", outcome.error == null)

        return JSONObject(outcome.json!!)
    }

    @After
    fun clearTier() {
        ShellTierHolder.install(null)
    }

    @Test
    fun `a ready shell tier produces and queues the archive`() {
        ShellTierHolder.install(
            object : ShellTier {
                override fun available(context: Context) = true

                override fun run(
                    context: Context,
                    command: String,
                    timeoutMs: Long,
                ): ShellRun {
                    // dumpstate writes the archive itself; the fake writes one at the path
                    // the command names, so the API's own file handling is what is tested.
                    val target = command.substringAfter("-o ").trim()
                    File(target).writeBytes(ByteArray(4096) { 7 })

                    return ShellRun(0, "ok", false, null)
                }
            },
        )

        val body = json(call("mode" to "full", "force" to "true"))

        assertEquals("collected", body.getString("result"))
        assertEquals("shell", body.getString("tier"))
        assertTrue(body.getString("queued").isNotEmpty())
        assertEquals(4096L, body.getLong("bytes"))
        assertEquals(64, body.getString("sha256").length)
    }

    @Test
    fun `a failing dumpstate is reported, not hidden`() {
        ShellTierHolder.install(
            object : ShellTier {
                override fun available(context: Context) = true

                override fun run(
                    context: Context,
                    command: String,
                    timeoutMs: Long,
                ): ShellRun = ShellRun(1, "dumpstate: permission denied", false, null)
            },
        )

        val body = json(call("mode" to "full", "force" to "true"))

        assertEquals("failed", body.getString("result"))
        assertTrue(body.getString("output").contains("permission denied"))
    }

    @Test
    fun `without the tier the answer says so`() {
        ShellTierHolder.install(null)

        val body = json(call("mode" to "readable", "force" to "true"))

        assertEquals("partial", body.getString("result"))
        assertTrue(body.getString("queued").isNotEmpty())
    }
}
