package com.vyzorix.bridge.apis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiCatalogue
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.SessionTokenRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The one write the bridge exposes: a sibling hands the agent a finding to publish.
 *
 * The behaviour worth pinning is the refusals — a report that is not JSON, one that is too
 * large, or a kind that is not a safe filename must never reach storage, because the agent
 * is what later publishes it.
 */
@RunWith(RobolectricTestRunner::class)
class AgentReportApiTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun call(vararg args: Pair<String, String>): ApiOutcome =
        ApiCatalogue.handlers.getValue("agent_report").handle(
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

    private fun json(outcome: ApiOutcome): JSONObject {
        assertTrue("unexpected error: ${outcome.error?.detail}", outcome.error == null)

        return JSONObject(outcome.json!!)
    }

    @Test
    fun `a report is stored, listed and read back`() {
        val posted =
            json(
                call(
                    "action" to "post",
                    "kind" to "softlock_state",
                    "source" to "com.vyzorix.launchdiag",
                    "payload" to """{"state":"locked","evidence":["usage"]}""",
                ),
            )
        assertEquals("posted", posted.getString("result"))

        val list = json(call("action" to "list"))
        assertTrue(list.getInt("count") >= 1)

        val read = json(call("action" to "read", "kind" to "softlock_state"))
        assertEquals("locked", read.getJSONObject("payload").getString("state"))
        assertEquals("com.vyzorix.launchdiag", read.getString("source"))
    }

    @Test
    fun `a payload that is not json is refused`() {
        val outcome = call("action" to "post", "kind" to "junk", "payload" to "not json")

        assertTrue("must be refused", outcome.error != null)
        assertTrue(outcome.error!!.detail.contains("JSON"))
    }

    @Test
    fun `an oversized payload is refused`() {
        val outcome =
            call(
                "action" to "post",
                "kind" to "big",
                "payload" to """{"a":"${"x".repeat(9000)}"}""",
            )

        assertTrue("must be refused", outcome.error != null)
        assertTrue(outcome.error!!.detail.contains("cap"))
    }

    @Test
    fun `a kind that is not a safe filename is refused`() {
        // A kind is lowercased before it is validated, so "UPPER" is accepted as
        // "upper" rather than refused — that is asserted separately below.
        for (kind in listOf("../etc", "with space", "a/b", "")) {
            val outcome = call("action" to "post", "kind" to kind, "payload" to """{"a":1}""")

            assertTrue("$kind must be refused", outcome.error != null)
        }
    }

    @Test
    fun `a kind is normalised to lowercase`() {
        val posted =
            json(call("action" to "post", "kind" to "SOFTLOCK_STATE", "payload" to """{"a":1}"""))

        assertEquals("softlock_state", posted.getString("kind"))
    }

    @Test
    fun `collect says unavailable when the probe is not installed`() {
        val body = json(call("action" to "collect", "kind" to "softlock_state"))

        assertEquals("unavailable", body.getString("result"))
        assertTrue(
            "the reason must name the missing probe: ${body.getString("detail")}",
            body.getString("detail").contains("not installed"),
        )
    }

    @Test
    fun `reading a kind that is not a safe filename is refused`() {
        // `read` turns the kind into a file name, so an unvalidated one walks out of the
        // report directory and hands app-private files back over the bridge.
        for (kind in listOf("../shared_prefs/secrets", "a/b", "")) {
            val outcome = call("action" to "read", "kind" to kind)

            assertTrue("$kind must be refused", outcome.error != null)
        }
    }

    @Test
    fun `reading an unreported kind says so instead of failing`() {
        val body = json(call("action" to "read", "kind" to "never_reported"))

        assertEquals("absent", body.getString("result"))
    }
}
