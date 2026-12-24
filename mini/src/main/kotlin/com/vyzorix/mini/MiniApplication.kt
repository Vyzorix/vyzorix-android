package com.vyzorix.mini

import android.app.Application
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import com.vyzorix.connector.CloudConnectionFactory
import com.vyzorix.connector.cloud.TlsPins
import com.vyzorix.service.CloudLinkProvider
import java.util.concurrent.TimeUnit

/**
 * The headless bootstrap agent: builds the cloud connection (enrollment, the
 * WebSocket, the OTA update client and the push plane). It deliberately does not
 * start the service: the accessibility gate posts the start notification, and
 * the user's tap on that notification starts [MiniService]. It also does not
 * install the container config or any engine - the mini only updates and
 * receives notifications.
 */
class MiniApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        // The accessibility gate runs in its own process; it needs no Firebase or
        // cloud setup there. Keeping the gate separate is what lets it survive a
        // crash in the main process.
        if (isGateProcess()) return

        Thread {
            runCatching { VyzorixFirebase.init(applicationContext) }
                .onFailure { Log.e(TAG, "firebase init failed", it) }
            runCatching {
                val token =
                    Tasks.await(
                        FirebaseMessaging.getInstance().token,
                        FCM_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS,
                    )
                if (!SignedDeviceApi(applicationContext).uploadFcmToken(token)) {
                    Log.w(TAG, "startup fcm token upload failed")
                }
            }.onFailure { Log.w(TAG, "could not obtain the fcm token", it) }
        }.apply { name = "mini-startup" }.start()

        CloudLinkProvider.installFactory {
            try {
                CloudConnectionFactory.create(
                    context = this,
                    baseUrl = CloudRuntimeConfig.baseUrl(this),
                    serverPublicKeyPem = BuildConfig.SERVER_PUBLIC_KEY,
                    appBuild =
                        CloudConnectionFactory.AppBuild(
                            BuildConfig.VERSION_NAME,
                            BuildConfig.VERSION_CODE,
                        ),
                    apkInstaller = AndroidApkInstaller(this),
                    tierHint = 0,
                    assetInstall = null,
                    // Empty in a build with no pins; the signing key still
                    // authenticates commands, this protects the transport.
                    tlsPins = TlsPins.parse(BuildConfig.TLS_PINS),
                )
            } catch (t: Throwable) {
                Log.e(TAG, "could not build the cloud connection", t)
                null
            }
        }

    }

    private fun isGateProcess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && getProcessName().endsWith(GATE_PROCESS)

    private companion object {
        const val TAG = "MiniApplication"
        const val FCM_TIMEOUT_SECONDS = 10L
        const val GATE_PROCESS = ":gate"
    }
}
