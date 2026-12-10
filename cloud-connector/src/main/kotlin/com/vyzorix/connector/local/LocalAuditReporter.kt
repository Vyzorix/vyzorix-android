package com.vyzorix.connector.local

import android.util.Log
import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.DeviceRequestSigner
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Flushes the local-mode audit buffer to the server.
 *
 * It runs on every reconnect, which is exactly when a device that was offline
 * has something to say. The batch is device-signed with the same `X-Vyzorix-*`
 * scheme as every other device call, so the server binds the events to the device
 * that recorded them.
 *
 * A failed flush keeps the events: they are only discarded after the server has
 * answered, so a half-open link loses nothing.
 */
class LocalAuditReporter(
    private val baseUrl: String,
    private val http: OkHttpClient,
    private val deviceId: String,
    private val signer: DeviceRequestSigner,
    private val queue: LocalAuditQueue,
) {
    /** Sends up to [BATCH] buffered events. Returns how many the server accepted. */
    fun flush(): Int {
        if (queue.size() == 0) return 0

        val batch = queue.pending().take(BATCH)
        if (batch.isEmpty()) return 0

        val body = CloudJson.outbound.encodeToString(BatchDto(batch)).toByteArray()
        val path = "/v1/device/$deviceId/terminal/local-audit"
        val request =
            Request
                .Builder()
                .url("$baseUrl$path")
                .post(body.toRequestBody(JSON_MEDIA))
                .apply {
                    signer
                        .headers("POST", path, body)
                        .forEach { (key, value) -> header(key, value) }
                }.build()

        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "local audit flush failed: HTTP ${response.code}")

                    return 0
                }

                queue.discard(batch.size)
                Log.i(TAG, "flushed ${batch.size} buffered local audit event(s)")

                batch.size
            }
        } catch (e: IOException) {
            Log.d(TAG, "local audit flush failed (will retry): ${e.message}")

            0
        }
    }

    @Serializable
    private data class BatchDto(
        val events: List<LocalAuditEvent>,
    )

    private companion object {
        const val TAG = "LocalAuditReporter"

        /** Bounded so one flush stays a single small request on a phone link. */
        const val BATCH = 200
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
