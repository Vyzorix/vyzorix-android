package com.vyzorix.connector.update

import android.util.Log
import com.vyzorix.connector.cloud.DeviceRequestSigner
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Reports what this device has installed to the server.
 *
 * The device is the authority on its own state: it verifies a digest, writes a
 * marker, and this sends the whole marker set to `POST /v1/device/{imei}/assets`.
 * The server stores it as a snapshot, so an asset the device no longer has stops
 * showing as installed. That is what lets the console answer "what is on this
 * device" and "which devices are behind" without replaying command history.
 *
 * It is device-signed with the same `X-Vyzorix-*` scheme as every other device
 * call, so the server binds the report to the device that sent it.
 */
class AssetStateReporter(
    private val baseUrl: String,
    private val http: OkHttpClient,
    private val deviceId: String,
    private val signer: DeviceRequestSigner,
    /** The current installed set; implemented by the app's asset lookup. */
    private val snapshot: () -> List<InstalledAsset>,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    /** Sends the snapshot. Never throws: a report is best-effort, the next one retries. */
    fun report() {
        val body = encode().toByteArray()
        val path = "/v1/device/$deviceId/assets"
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

        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "asset report failed: HTTP ${response.code}")
                }
            }
        } catch (e: IOException) {
            Log.d(TAG, "asset report failed (ignored): ${e.message}")
        }
    }

    private fun encode(): String {
        val assets =
            snapshot()
                .filter { it.healthy }
                .map {
                    AssetStateDto(
                        kind = it.kind,
                        name = it.name,
                        version = it.version,
                        sha256 = it.sha256,
                        arch = archOf(it.name),
                        state = STATE_INSTALLED,
                        installedAt = System.currentTimeMillis(),
                    )
                }

        return json.encodeToString(AssetSnapshotDto(assets))
    }

    @Serializable
    private data class AssetSnapshotDto(
        val assets: List<AssetStateDto>,
    )

    @Serializable
    private data class AssetStateDto(
        val kind: String,
        val name: String,
        val version: String,
        val sha256: String,
        val arch: String,
        val state: String,
        val installedAt: Long,
    )

    private companion object {
        const val TAG = "AssetStateReporter"
        const val STATE_INSTALLED = "installed"
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** Same normalisation the server's classifier uses. */
        fun archOf(name: String): String =
            when {
                name.contains("arm64") || name.contains("aarch64") -> "arm64"
                name.contains("x86_64") || name.contains("amd64") -> "x86_64"
                name.contains("armeabi-v7a") || name.contains("armhf") -> "armeabi-v7a"
                else -> ""
            }
    }
}
