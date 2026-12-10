package com.vyzorix.agent

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.SessionTokenRegistry
import com.vyzorix.bridge.apis.AppActivitiesApi
import com.vyzorix.bridge.apis.AppLaunchApi
import com.vyzorix.bridge.apis.LauncherAppsApi
import org.json.JSONObject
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
}
