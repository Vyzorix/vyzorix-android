package com.vyzorix.mini

import android.app.Application
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import com.vyzorix.connector.CloudConnectionFactory
import com.vyzorix.service.CloudLinkProvider
import java.util.concurrent.TimeUnit

/**
 * The headless bootstrap agent: builds the cloud connection (enrollment, the
 * WebSocket, the OTA update client and the push plane) and starts the service.
 * It deliberately does not install the container config or any engine - the mini
 * only updates and receives notifications.
 */
class MiniApplication : Application() {
    override fun onCreate() {
        super.onCreate()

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
                )
            } catch (t: Throwable) {
                Log.e(TAG, "could not build the cloud connection", t)
                null
            }
        }

        MiniService.start(this)
    }

    private companion object {
        const val TAG = "MiniApplication"
        const val FCM_TIMEOUT_SECONDS = 10L
    }
}
