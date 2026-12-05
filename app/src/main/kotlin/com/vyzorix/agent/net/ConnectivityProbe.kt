package com.vyzorix.agent.net

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * Asks Google's connectivity endpoints two questions other apps also ask: can this
 * device reach the internet right now, and how far off is its clock?
 *
 * `generate_204` answers the first with a status code and no body, which is why it
 * is the endpoint Android itself uses — a captive portal answers 200 with a page,
 * so "204 and nothing else" is a reachability signal that cannot be faked by a
 * portal. The `Date` response header answers the second: comparing it to the local
 * clock gives the skew that makes signed requests fail with "timestamp out of
 * window" when it is large.
 *
 * The result is cached because the status command must answer instantly; a blocking
 * probe inside a command executor would stall the WebSocket read loop.
 */
object ConnectivityProbe {
    private const val TAG = "ConnectivityProbe"

    private val ENDPOINTS =
        listOf(
            "https://connectivitycheck.gstatic.com/generate_204",
            "https://www.gstatic.com/generate_204",
        )

    @Volatile
    private var cached: String? = null

    /** The last probe result as JSON, or null before the first probe. */
    fun lastJson(): String? = cached

    /** Runs the probe now and caches it. Blocking: call from a background thread. */
    fun probeNow(): String {
        val started = System.currentTimeMillis()
        var lastError = "no endpoint tried"

        for (endpoint in ENDPOINTS) {
            try {
                val connection = (URL(endpoint).openConnection() as HttpURLConnection)
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"

                try {
                    val status = connection.responseCode
                    val latency = System.currentTimeMillis() - started
                    val serverTime = connection.getHeaderFieldDate("Date", 0L)
                    val skew = if (serverTime > 0) serverTime - System.currentTimeMillis() else 0L
                    val online = status == HTTP_NO_CONTENT

                    val json =
                        buildString {
                            append('{')
                            append("\"online\":").append(online).append(',')
                            append("\"httpStatus\":").append(status).append(',')
                            append("\"latencyMs\":").append(latency).append(',')
                            append("\"serverTimeSkewMs\":").append(skew).append(',')
                            append("\"endpoint\":\"").append(endpoint).append('"')
                            append('}')
                        }

                    cached = json

                    return json
                } finally {
                    connection.disconnect()
                }
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                Log.w(TAG, "probe failed for $endpoint", t)
            }
        }

        val json =
            buildString {
                append('{')
                append("\"online\":false,")
                append("\"httpStatus\":0,")
                append("\"latencyMs\":").append(System.currentTimeMillis() - started).append(',')
                append("\"serverTimeSkewMs\":0,")
                append("\"error\":\"").append(lastError.replace("\"", "'")).append('"')
                append('}')
            }

        cached = json

        return json
    }

    private const val TIMEOUT_MS = 5_000
    private const val HTTP_NO_CONTENT = 204
}
