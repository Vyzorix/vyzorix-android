package com.vyzorix.agent.firebase

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.appcheck.AppCheckProvider
import com.google.firebase.appcheck.AppCheckProviderFactory
import com.google.firebase.appcheck.AppCheckToken
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.vyzorix.agent.BuildConfig
import java.util.concurrent.TimeUnit

/**
 * One place where Firebase is initialised.
 *
 * App Check is the part that matters to the server: `/v1/device/inbox` refuses a
 * request without a valid `X-Firebase-AppCheck`, so a device that cannot mint a
 * token is a device that cannot register. Debug builds use a fixed token (compiled
 * in, registered in the Firebase project) because an emulator has no Play Integrity;
 * release builds use Play Integrity.
 */
object VyzorixFirebase {
    private const val TAG = "VyzorixFirebase"

    /** App Check must answer within this window or the signed request goes without. */
    private const val APP_CHECK_TIMEOUT_SECONDS = 10L

    @Volatile
    private var analytics: FirebaseAnalytics? = null

    fun init(context: Context) {
        FirebaseApp.initializeApp(context)

        val factory: AppCheckProviderFactory =
            if (BuildConfig.DEBUG) {
                if (BuildConfig.APP_CHECK_DEBUG_TOKEN.isNotEmpty()) {
                    FixedDebugAppCheckProviderFactory(BuildConfig.APP_CHECK_DEBUG_TOKEN)
                } else {
                    // No fixed token configured: the SDK generates one and prints it to
                    // logcat, which must then be registered in the console.
                    DebugAppCheckProviderFactory.getInstance()
                }
            } else {
                PlayIntegrityAppCheckProviderFactory.getInstance()
            }

        FirebaseAppCheck.getInstance().installAppCheckProviderFactory(factory)
        analytics = FirebaseAnalytics.getInstance(context)

        Log.i(TAG, "firebase initialised (appCheck=${factory.javaClass.simpleName})")
    }

    /**
     * An App Check token for the `X-Firebase-AppCheck` header, or null.
     *
     * Called from background threads only: `Tasks.await` throws on the main thread,
     * and every caller here (the FCM service, the token uploader) is off-main.
     */
    fun appCheckToken(): String? =
        try {
            Tasks
                .await(
                    FirebaseAppCheck.getInstance().getAppCheckToken(false),
                    APP_CHECK_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS,
                ).token
        } catch (t: Throwable) {
            Log.w(TAG, "app check token unavailable", t)
            null
        }

    fun event(
        name: String,
        params: Map<String, String> = emptyMap(),
    ) {
        val a = analytics ?: return

        runCatching {
            val bundle = android.os.Bundle()
            params.forEach { (k, v) -> bundle.putString(k, v) }
            a.logEvent(name, bundle)
        }
    }
}

/**
 * An App Check provider that returns a fixed, pre-registered debug token.
 *
 * The stock debug factory mints a random token per install and prints it to logcat,
 * which makes automated verification impossible: the token must be added in the
 * console by hand first. A fixed token, registered once through the App Check API,
 * is deterministic, so a debug build can be verified end to end.
 */
class FixedDebugAppCheckProvider(
    private val token: String,
) : AppCheckProvider {
    override fun getToken(): com.google.android.gms.tasks.Task<AppCheckToken> =
        Tasks.forResult(
            FixedAppCheckToken(token, System.currentTimeMillis() + TOKEN_TTL_MS),
        )

    private companion object {
        const val TOKEN_TTL_MS = 60 * 60 * 1000L
    }
}

/** [AppCheckToken] is abstract; this is the fixed-token implementation. */
private class FixedAppCheckToken(
    private val value: String,
    private val expiresAtMs: Long,
) : AppCheckToken() {
    override fun getToken(): String = value

    override fun getExpireTimeMillis(): Long = expiresAtMs
}

class FixedDebugAppCheckProviderFactory(
    private val token: String,
) : AppCheckProviderFactory {
    override fun create(firebaseApp: FirebaseApp): AppCheckProvider =
        FixedDebugAppCheckProvider(token)
}
