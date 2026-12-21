package com.vyzorix.bridge.apis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.SessionTokenRegistry
import com.vyzorix.launcher.LauncherIconStore
import com.vyzorix.screens.IntentExtra
import com.vyzorix.screens.ScreenErrors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The launcher contract's argument rules, asserted where they are enforced.
 *
 * These are the refusals a console depends on: an unknown extra type is not silently
 * coerced, an implicit intent is refused rather than broadcast, and a missing package
 * is an answer rather than a crash. The happy paths that need a real
 * `PackageManager` (icons, the inventory) are covered on the emulator by
 * `LauncherApisLiveTest`.
 */
@RunWith(RobolectricTestRunner::class)
class LauncherContractTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun call(
        name: String,
        args: Map<String, String>,
    ): ApiCall {
        val token = SessionTokenRegistry().issue("unit", "dev-1", "user-1", setOf(name))

        return ApiCall(context, token, args)
    }

    private fun fail(
        name: String,
        args: Map<String, String>,
    ): ApiOutcome =
        when (name) {
            LauncherIconApi.NAME -> LauncherIconApi.handle(call(name, args))
            AppLaunchApi.NAME -> AppLaunchApi.handle(call(name, args))
            AppActivitiesApi.NAME -> AppActivitiesApi.handle(call(name, args))
            else -> error("unexpected api $name")
        }

    @Test
    fun `typed extras are read as the contract writes them`() {
        val parsed =
            LaunchArgs.parse(
                mapOf(
                    "action" to "android.intent.action.VIEW",
                    "categories" to
                        "android.intent.category.BROWSABLE,android.intent.category.DEFAULT",
                    "data" to "https://example.com/a",
                    "extras" to
                        """{"id":{"type":"int","value":"7"},"ok":{"type":"bool","value":"true"}}""",
                    "flags" to "0x10000000",
                ),
            )

        assertTrue(parsed is ParsedLaunch.Ok)
        val intent = (parsed as ParsedLaunch.Ok).intent
        assertEquals("android.intent.action.VIEW", intent.action)
        assertEquals(2, intent.categories.size)
        assertEquals("https://example.com/a", intent.data)
        assertEquals(0x10000000, intent.flags)
        assertEquals(IntentExtra.Type.INT, intent.extras.first { it.key == "id" }.type)
        assertEquals(IntentExtra.Type.BOOL, intent.extras.first { it.key == "ok" }.type)
    }

    @Test
    fun `an unknown extra type is invalid args rather than a coercion`() {
        val parsed =
            LaunchArgs.parse(
                mapOf("extras" to """{"id":{"type":"decimal","value":"1.5"}}"""),
            )

        assertTrue(parsed is ParsedLaunch.Invalid)
        assertEquals(BridgeErrorKind.INVALID_ARGS, (parsed as ParsedLaunch.Invalid).code)
    }

    @Test
    fun `an extra whose value does not parse is invalid args`() {
        val parsed = LaunchArgs.parse(mapOf("extras" to """{"id":{"type":"int","value":"abc"}}"""))

        assertTrue(parsed is ParsedLaunch.Invalid)
        assertEquals(BridgeErrorKind.INVALID_ARGS, (parsed as ParsedLaunch.Invalid).code)
    }

    @Test
    fun `an implicit intent is refused, not broadcast`() {
        val outcome = fail(AppLaunchApi.NAME, mapOf("action" to "android.intent.action.VIEW"))

        assertFalse(outcome.isOk)
        assertEquals(ScreenErrors.IMPLICIT_INTENT_REFUSED, outcome.error?.kind)
    }

    @Test
    fun `a launch with no package and no intent is invalid args`() {
        val outcome = fail(AppLaunchApi.NAME, emptyMap())

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
    }

    @Test
    fun `app_activities requires a package`() {
        val outcome = fail(AppActivitiesApi.NAME, emptyMap())

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
    }

    @Test
    fun `app_activities reports an unknown package as invalid args`() {
        val outcome = fail(AppActivitiesApi.NAME, mapOf("package" to "com.example.absent"))

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
    }

    @Test
    fun `launcher_icon rejects a format it cannot encode`() {
        val outcome =
            fail(LauncherIconApi.NAME, mapOf("package" to "com.example", "format" to "gif"))

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
    }

    @Test
    fun `launcher_icon reports a missing package by name`() {
        val outcome = fail(LauncherIconApi.NAME, mapOf("package" to "com.example.absent"))

        assertFalse(outcome.isOk)
        assertEquals(LauncherIconApi.NO_SUCH_PACKAGE, outcome.error?.kind)
    }

    @Test
    fun `launcher_icon clamps a size into the supported range`() {
        assertEquals(LauncherIconStore.MIN_SIZE, LauncherIconStore.clampSize(1))
        assertEquals(LauncherIconStore.MAX_SIZE, LauncherIconStore.clampSize(4_096))
        assertEquals(96, LauncherIconStore.clampSize(96))
    }

    @Test
    fun `a boolean argument accepts the spellings a console sends`() {
        // `"1".toBooleanStrictOrNull()` is null, which silently turned `icons=1` into
        // "no icons" on a live device. Both spellings must mean the same thing.
        assertTrue(booleanArg("1", default = false))
        assertTrue(booleanArg("true", default = false))
        assertTrue(booleanArg(" TRUE ", default = false))
        assertFalse(booleanArg("0", default = true))
        assertFalse(booleanArg("false", default = true))
        assertTrue("an absent argument keeps its default", booleanArg(null, default = true))
        assertFalse("an absent argument keeps its default", booleanArg(null, default = false))
        assertTrue(
            "an unknown value keeps the documented default",
            booleanArg("maybe", default = true),
        )
    }

    @Test
    fun `the icon hash is stable and content addressed`() {
        val first = LauncherIconStore.hashOf(byteArrayOf(1, 2, 3))
        val second = LauncherIconStore.hashOf(byteArrayOf(1, 2, 3))
        val different = LauncherIconStore.hashOf(byteArrayOf(1, 2, 4))

        assertEquals(first, second)
        assertFalse(first == different)
        assertEquals("first 16 hex characters of sha-256", 16, first.length)
        assertNotNull(JSONObject().put("hash", first).optString("hash"))
    }
}
