package com.vyzorix.connector.local

import android.util.Log
import com.vyzorix.connector.cloud.CloudJson
import com.vyzorix.connector.cloud.DeviceRequestSigner
import java.io.IOException
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Asks the server which local leases this device must stop honouring.
 *
 * A revocation pushed while the device was offline would otherwise never arrive,
 * and the lease would keep working until its own expiry — the one hole in a lease
 * model that revocation exists to close. The call is device-signed, so the server
 * binds the answer to this device.
 */
class LocalRevocationClient(
    private val baseUrl: String,
    private val http: OkHttpClient,
    private val deviceId: String,
    private val signer: DeviceRequestSigner,
) {
    /** The revoked grant ids, or an empty list when the server cannot be reached. */
    fun fetch(): List<String> {
        val path = "/v1/device/$deviceId/terminal/local-revocations"
        val request =
            Request
                .Builder()
                .url("$baseUrl$path")
                .get()
                .apply {
                    signer
                        .headers("GET", path, ByteArray(0))
                        .forEach { (key, value) -> header(key, value) }
                }.build()

        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "local revocation fetch failed: HTTP ${response.code}")

                    return emptyList()
                }

                val body = response.body?.string().orEmpty()
                CloudJson.json
                    .decodeFromString(RevocationListDto.serializer(), body)
                    .revocations
                    .mapNotNull { it.grantId.takeIf(String::isNotEmpty) }
            }
        } catch (e: IOException) {
            Log.d(TAG, "local revocation fetch failed (will retry): ${e.message}")

            emptyList()
        } catch (e: Exception) {
            // A malformed answer is not worth a crash or a retry loop: the push path
            // still covers a device that is online.
            Log.w(TAG, "local revocation answer was not understood: ${e.message}")

            emptyList()
        }
    }

    @Serializable
    private data class RevocationListDto(
        val revocations: List<RevocationDto> = emptyList(),
    )

    @Serializable
    private data class RevocationDto(
        val grantId: String = "",
    )

    private companion object {
        const val TAG = "LocalRevocationClient"
    }
}
