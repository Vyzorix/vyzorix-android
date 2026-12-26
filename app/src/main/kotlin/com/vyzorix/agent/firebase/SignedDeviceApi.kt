package com.vyzorix.agent.firebase

import android.content.Context
import android.util.Log
import com.vyzorix.agent.BuildConfig
import com.vyzorix.agent.CloudRuntimeConfig
import com.vyzorix.connector.cloud.DeviceRequestSigner
import com.vyzorix.connector.cloud.TlsPins
import com.vyzorix.connector.identity.KeystoreDeviceIdentity
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The device's stable identity, read from the same file the connector writes.
 *
 * Both halves must agree: the connector enrolls with this uuid, so a second,
 * independently generated id here would report results for a device the server has
 * never seen.
 */
object AppIdentity {
    fun uuid(context: Context): String {
        val file = File(context.filesDir, "device.uuid")
        if (file.exists()) {
            val existing = file.readText().trim()
            if (existing.isNotEmpty()) return existing
        }

        val generated = UUID.randomUUID().toString()
        file.writeText(generated)

        return generated
    }
}

/**
 * The two device-signed calls the app makes outside the WebSocket: refreshing its
 * FCM token, and reporting a command result when the push path carried the command.
 *
 * Both are signed with the device's Keystore key using the same canonical string as
 * the connector (`DeviceRequestSigner`), and both carry an App Check token so the
 * request is attributable to this app on this device.
 */
class SignedDeviceApi(
    private val context: Context,
) {
    private val baseUrl = CloudRuntimeConfig.baseUrl(context)

    private val http by lazy {
        OkHttpClient
            .Builder()
            .apply {
                // Same pins as the connector's WebSocket client; empty means unpinned.
                TlsPins
                    .pinner(
                        TlsPins.hostOf(baseUrl),
                        TlsPins.effective(context, TlsPins.parse(BuildConfig.TLS_PINS)),
                    )
                    ?.let { certificatePinner(it) }
            }.build()
    }

    private val deviceId by lazy { AppIdentity.uuid(context) }

    private val requestSigner by lazy {
        DeviceRequestSigner(
            signer =
                KeystoreDeviceIdentity(
                    KeyStore.getInstance(KeystoreDeviceIdentity.ANDROID_KEYSTORE),
                ),
            deviceId = deviceId,
        )
    }

    val configured: Boolean get() = baseUrl.isNotEmpty()

    /** `PATCH /v1/device/{id}/fcm-token`. True when the server accepted it. */
    fun uploadFcmToken(token: String): Boolean {
        val path = "/v1/device/$deviceId/fcm-token"
        val body = """{"fcmToken":"${jsonEscape(token)}"}""".toByteArray()

        return call("PATCH", path, body)
    }

    /** `POST /v1/device/{id}/command/{dispatchId}/result`. */
    fun reportResult(
        dispatchId: String,
        success: Boolean,
        output: String,
    ): Boolean {
        val path = "/v1/device/$deviceId/command/$dispatchId/result"
        val body =
            """{"success":$success,"output":"${jsonEscape(output)}"}""".toByteArray()

        return call("POST", path, body)
    }

    @Suppress("SwallowedException")
    private fun call(
        method: String,
        path: String,
        body: ByteArray,
    ): Boolean {
        if (!configured) return false

        val request =
            try {
                Request
                    .Builder()
                    .url("$baseUrl$path")
                    .method(method, body.toRequestBody(JSON))
                    .apply {
                        requestSigner.headers(method, path, body).forEach { (k, v) -> header(k, v) }
                        VyzorixFirebase.appCheckToken()?.let { header(HEADER_APP_CHECK, it) }
                    }.build()
            } catch (t: Throwable) {
                Log.w(TAG, "could not build $method $path", t)

                return false
            }

        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "$method $path -> HTTP ${response.code}")
                }

                response.isSuccessful
            }
        } catch (e: IOException) {
            Log.w(TAG, "$method $path failed", e)

            false
        }
    }

    private companion object {
        const val TAG = "SignedDeviceApi"
        const val HEADER_APP_CHECK = "X-Firebase-AppCheck"
        val JSON = "application/json; charset=utf-8".toMediaType()

        fun jsonEscape(s: String): String =
            s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
    }
}
