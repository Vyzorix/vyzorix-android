package com.vyzorix.agent

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiCatalogue
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.SessionTokenRegistry
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The diagnostics APIs, called on a real device.
 *
 * `ApiSmokeTest` runs them on Robolectric, which supplies framework defaults rather than
 * a device: `/proc` entries are absent, SELinux is not enforced, and a mount table is
 * invented. These handlers read exactly that kind of state, so the questions worth asking
 * live are different — does `diagnose` see a real fingerprint, does `crash_bundle` plan a
 * real source table, does `transfer` actually copy and hash, does `ui_read` honestly
 * report that accessibility is off.
 *
 * The assertions are on behaviour that must hold on any device, never on a particular
 * device's values, so the same test is meaningful on a phone.
 */
@RunWith(AndroidJUnit4::class)
class NewApiDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun token() =
        SessionTokenRegistry().issue(
            "device-test",
            "dev-1",
            "op-1",
            apiAllowlist = ApiCatalogue.names.toSet(),
        )

    private fun call(
        api: String,
        vararg args: Pair<String, String>,
    ): ApiOutcome {
        val handler =
            ApiCatalogue.handlers[api] ?: error("$api is not registered in the catalogue")

        return handler.handle(ApiCall(context, token(), args.toMap()))
    }

    private fun json(outcome: ApiOutcome): JSONObject {
        assertTrue("$outcome reported an error", outcome.error == null)
        assertFalse("no json body", outcome.json.isNullOrEmpty())

        return JSONObject(outcome.json!!)
    }

    @Test
    fun diagnoseSeesTheDevice() {
        val body = json(call("diagnose"))

        assertTrue(body.getJSONObject("identity").getString("fingerprint").isNotEmpty())
        assertTrue(body.getString("verdict") in setOf("ready", "degraded"))
        assertEquals(body.getInt("gapCount"), body.getJSONArray("gaps").length())
        // Permissive on a userdebug image, enforcing on a phone: the field must exist,
        // not be true.
        assertTrue(body.getJSONObject("runtime").has("selinuxEnforcing"))
    }

    @Test
    fun execProbeReportsARouteTable() {
        val body = json(call("exec_probe"))
        val routes = body.getJSONArray("routes")

        assertTrue("no routes reported", routes.length() >= 5)
        assertEquals(body.getInt("allowedCount"), countAllowed(routes))
        assertTrue(body.getJSONArray("mounts").length() > 0)
    }

    @Test
    fun eventLogHasThisStartAndReportsStats() {
        val stat = json(call("event_log", "action" to "stat"))

        assertTrue("the log has no entries", stat.getLong("lastSeq") >= 1)
        assertTrue(stat.getJSONObject("kinds").has("agent.start"))
    }

    @Test
    fun crashBundlePlansItsSources() {
        val plan = json(call("crash_bundle", "action" to "plan"))

        assertTrue(plan.getJSONArray("sources").length() >= 5)
        assertTrue(plan.getString("labels").contains("tombstones"))
    }

    @Test
    fun crashBundleCollectsAndQueues() {
        val collected = json(call("crash_bundle", "include" to "tombstones", "force" to "true"))

        assertEquals("collected", collected.getString("result"))
        assertTrue(collected.getString("queued").isNotEmpty())

        val outbox = json(call("outbox", "action" to "list"))
        assertTrue(outbox.getInt("count") >= 1)
    }

    @Test
    fun uiReadIsHonestWhenAccessibilityIsOff() {
        val body = json(call("ui_read"))

        assertEquals("unavailable", body.getString("result"))
        assertTrue(body.getJSONArray("nodes").length() == 0)
    }

    @Test
    fun fsMetaReadsASystemPath() {
        val body = json(call("fs_meta", "path" to "/system"))

        assertEquals("ok", body.getString("result"))
        assertTrue(body.getBoolean("exists"))
        assertTrue(body.getJSONObject("mount").getString("mountPoint").isNotEmpty())
    }

    @Test
    fun packageDiffSnapshotsThePackageTable() {
        val snapshot = json(call("package_diff", "action" to "snapshot"))

        assertTrue("no packages snapshotted", snapshot.getInt("packages") > 10)
    }

    @Test
    fun transferCopiesAndHashes() {
        val source = File(context.cacheDir, "transfer-source.bin")
        val target = File(context.cacheDir, "transfer-target.bin")
        source.writeBytes(ByteArray(300_000) { (it % 251).toByte() })
        target.delete()

        val enqueued =
            json(
                call(
                    "transfer",
                    "action" to "enqueue",
                    "source" to source.path,
                    "target" to target.path,
                ),
            )
        val id = enqueued.getString("id")

        // Two bounded steps, so the resume path is exercised rather than one big copy.
        json(call("transfer", "action" to "run", "id" to id, "maxBytes" to "131072"))
        val second = json(call("transfer", "action" to "run", "id" to id, "maxBytes" to "1048576"))

        assertEquals("DONE", second.getString("state"))
        assertEquals(source.length(), target.length())
        assertTrue("hash not recorded", second.getString("sha256").length == 64)
        assertTrue(source.readBytes().contentEquals(target.readBytes()))
    }

    @Test
    fun bugreportFallsBackToWhatItCanRead() {
        val body = json(call("bugreport", "mode" to "readable", "force" to "true"))

        assertEquals("partial", body.getString("result"))
        assertTrue(body.getString("queued").isNotEmpty())
    }

    @Test
    fun escalationAssistListsGrants() {
        val body = json(call("escalation_assist", "action" to "list"))

        assertEquals("list", body.getString("result"))
        assertTrue(body.getJSONArray("grants").length() >= 7)
    }

    @Test
    fun userPromptTimesOutCleanly() {
        val body =
            json(
                call(
                    "user_prompt",
                    "title" to "device test",
                    "text" to "nobody will answer this",
                    "choices" to "ok=OK,cancel=Cancel",
                    "waitMs" to "1000",
                ),
            )

        assertEquals("timeout", body.getString("result"))
        assertFalse(body.getBoolean("answered"))
    }

    @Test
    fun unknownActionIsRefusedWithTheList() {
        val outcome = call("event_log", "action" to "nonsense")

        assertTrue("an unknown action must be refused", outcome.error != null)
        assertTrue(
            "the refusal must name the valid actions, was: ${outcome.error!!.detail}",
            outcome.error!!.detail.contains("expected tail|since|stat"),
        )
    }

    private fun countAllowed(routes: org.json.JSONArray): Int =
        (0 until routes.length()).count {
            routes
                .getJSONObject(
                    it,
                ).optString("verdict") == "allowed"
        }
}
