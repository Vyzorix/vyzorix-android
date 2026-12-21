package com.vyzorix.agent

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.SessionTokenRegistry
import com.vyzorix.bridge.apis.AppActivitiesApi
import com.vyzorix.bridge.apis.AppLaunchApi
import com.vyzorix.bridge.apis.LauncherAppsApi
import com.vyzorix.bridge.apis.LauncherFavouriteApi
import com.vyzorix.bridge.apis.LauncherFavouritesApi
import com.vyzorix.bridge.apis.LauncherIconApi
import com.vyzorix.bridge.apis.LauncherInventoryApi
import com.vyzorix.bridge.apis.LauncherRecentsApi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The launcher APIs, on a real device, through their real handlers.
 *
 * The JVM test proves the shape; this proves the platform answers. It deliberately
 * does not need the container: `launcher_apps`, `app_activities` and a tier-1
 * `app_launch` are `PackageManager` and `NotificationManager` work, and the
 * container is the one thing this test can skip without weakening the claim.
 */
@RunWith(AndroidJUnit4::class)
class LauncherApisLiveTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun call(
        name: String,
        args: Map<String, String>,
    ): ApiOutcome {
        val token =
            SessionTokenRegistry().issue(
                "live",
                "dev-1",
                "user-1",
                apiAllowlist = setOf(name),
            )
        val call = ApiCall(context, token, args)

        return when (name) {
            LauncherAppsApi.NAME -> LauncherAppsApi.handle(call)
            AppActivitiesApi.NAME -> AppActivitiesApi.handle(call)
            AppLaunchApi.NAME -> AppLaunchApi.handle(call)
            LauncherIconApi.NAME -> LauncherIconApi.handle(call)
            LauncherInventoryApi.NAME -> LauncherInventoryApi.handle(call)
            LauncherRecentsApi.NAME -> LauncherRecentsApi.handle(call)
            LauncherFavouriteApi.NAME -> LauncherFavouriteApi.handle(call)
            LauncherFavouritesApi.NAME -> LauncherFavouritesApi.handle(call)
            else -> error("unknown api $name")
        }
    }

    @Test(timeout = 60_000)
    fun launcherAppsListsTheSettingsPackage() {
        val outcome = call(LauncherAppsApi.NAME, mapOf("limit" to "500"))
        assertTrue(outcome.error?.detail ?: "", outcome.isOk)

        val json = JSONObject(outcome.json!!)
        val packages = json.getJSONArray("packages")
        val names =
            (0 until packages.length()).map {
                packages
                    .getJSONObject(
                        it,
                    ).getString("packageName")
            }

        assertTrue(
            "com.android.settings must be listed, got ${names.size} packages",
            "com.android.settings" in names,
        )
    }

    @Test(timeout = 60_000)
    fun appActivitiesListsSettingsActivities() {
        val outcome = call(AppActivitiesApi.NAME, mapOf("package" to "com.android.settings"))
        assertTrue(outcome.error?.detail ?: "", outcome.isOk)

        val json = JSONObject(outcome.json!!)
        assertTrue("settings must expose activities", json.getInt("count") > 0)
    }

    @Test(timeout = 60_000)
    fun appLaunchOnHeadlessDeviceIsPendingUser() {
        val outcome = call(AppLaunchApi.NAME, mapOf("package" to "com.android.settings"))
        assertTrue(outcome.error?.detail ?: "", outcome.isOk)

        val result = JSONObject(outcome.json!!).optString("result")
        assertTrue(
            "expected pending_user (tier 1) or started (tier 2+), got '$result'",
            result == "pending_user" || result == "started",
        )
    }

    @Test(timeout = 60_000)
    fun launcherAppsIncludesDisabledComponents() {
        val json = JSONObject(call(LauncherAppsApi.NAME, mapOf("limit" to "500")).json!!)
        assertTrue(
            "disabled components are visible by default",
            json.getBoolean("includeDisabled"),
        )

        val narrow =
            JSONObject(
                call(
                    LauncherAppsApi.NAME,
                    mapOf("limit" to "1", "includeDisabled" to "false"),
                ).json!!,
            )
        assertTrue(
            "includeDisabled=false is honoured",
            !narrow.getBoolean("includeDisabled"),
        )
    }

    @Test(timeout = 180_000)
    fun launcherAppsWithIconsStaysWithinTheRequestBudget() {
        val started = System.currentTimeMillis()
        val outcome = call(LauncherAppsApi.NAME, mapOf("limit" to "500", "icons" to "1"))
        val elapsed = System.currentTimeMillis() - started
        assertTrue(outcome.error?.detail ?: "", outcome.isOk)

        val packages = JSONObject(outcome.json!!).getJSONArray("packages")
        val hashed =
            (0 until packages.length()).count {
                !packages.getJSONObject(it).isNull("iconHash")
            }

        Log.i(
            "LauncherTiming",
            "icons=1 ${packages.length()} packages in ${elapsed}ms, $hashed hashed",
        )
        assertTrue("icons=1 must hash at least one icon", hashed > 0)
        assertTrue("icons=1 took ${elapsed}ms for ${packages.length()} packages", elapsed < 60_000)
    }

    @Test(timeout = 120_000)
    fun launcherIconRendersSettingsAndHashesIt() {
        val outcome = call(LauncherIconApi.NAME, mapOf("package" to "com.android.settings"))
        assertTrue(outcome.error?.detail ?: "", outcome.isOk)

        val json = JSONObject(outcome.json!!)
        assertEquals("first 16 hex of sha-256", 16, json.getString("hash").length)
        assertTrue("the payload is base64", json.getString("data").isNotEmpty())
        assertTrue("the size is bounded", json.getInt("bytes") in 1..(256 * 1024))
        assertTrue(json.getInt("width") in 24..256)
        assertTrue(
            "source is one of the contract's four",
            json.getString("source") in setOf("activity", "application", "adaptive", "fallback"),
        )
    }

    @Test(timeout = 120_000)
    fun launcherInventorySnapshotsAndAnswersADelta() {
        val full = JSONObject(call(LauncherInventoryApi.NAME, emptyMap()).json!!)
        assertTrue("the inventory lists packages", full.getInt("count") > 0)
        val cursor = full.getString("cursor")

        val delta = JSONObject(call(LauncherInventoryApi.NAME, mapOf("since" to cursor)).json!!)
        assertEquals(
            "a second call with the cursor has nothing new",
            0,
            delta.getJSONArray("packages").length(),
        )
        assertEquals("the cursor does not go backwards", cursor, delta.getString("cursor"))
    }

    @Test(timeout = 60_000)
    fun favouritesRoundTripAndRecentsAreWrittenOnLaunch() {
        val pin =
            JSONObject(
                call(
                    LauncherFavouriteApi.NAME,
                    mapOf("package" to "com.android.settings", "favourite" to "true"),
                ).json!!,
            )
        assertTrue("the pin is recorded", pin.getBoolean("favourite"))

        val list = JSONObject(call(LauncherFavouritesApi.NAME, emptyMap()).json!!)
        val pinned =
            (0 until list.getJSONArray("entries").length()).any {
                list.getJSONArray("entries").getJSONObject(it).getString("package") ==
                    "com.android.settings"
            }
        assertTrue("the pin is listed", pinned)

        call(AppLaunchApi.NAME, mapOf("package" to "com.android.settings"))
        val recents = JSONObject(call(LauncherRecentsApi.NAME, emptyMap()).json!!)
        val recorded =
            (0 until recents.getJSONArray("entries").length()).any {
                recents.getJSONArray("entries").getJSONObject(it).getString("package") ==
                    "com.android.settings"
            }
        assertTrue("a successful launch is a recent", recorded)

        call(
            LauncherFavouriteApi.NAME,
            mapOf(
                "package" to "com.android.settings",
                "favourite" to "false",
            ),
        )
        call(LauncherRecentsApi.NAME, mapOf("clear" to "true"))
    }
}
