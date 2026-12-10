package com.vyzorix.agent

import android.content.Context
import android.util.Log

/**
 * The cloud base URL, with a runtime override.
 *
 * The URL is normally compiled in (`BuildConfig.CLOUD_BASE_URL`). A stopgap host
 * (a Codespace, a tunnel, a staging deployment) changes that URL, and rebuilding
 * and re-signing the APK for every stopgap is slow. The launcher therefore accepts
 * an `--es cloud_url <url>` extra and persists it here; [baseUrl] returns the
 * override when one is set and valid, otherwise the compiled-in value.
 *
 * This is safe for the trust model: the pinned server public key still
 * authenticates every config and command, so pointing at another URL cannot make
 * the device trust another server.
 */
object CloudRuntimeConfig {
    private const val PREFS = "vyzorix.runtime"
    private const val KEY_BASE_URL = "cloud_base_url"
    private const val TAG = "CloudRuntimeConfig"

    fun baseUrl(context: Context): String {
        val override =
            context
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_BASE_URL, null)
        val chosen = override?.takeIf(::isHttpUrl) ?: BuildConfig.CLOUD_BASE_URL

        return chosen.trimEnd('/')
    }

    /** Persists an override. Returns false when [raw] is not an http(s) URL. */
    fun setBaseUrl(
        context: Context,
        raw: String?,
    ): Boolean {
        val url = raw?.trim()?.trimEnd('/').orEmpty()
        if (!isHttpUrl(url)) return false

        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BASE_URL, url)
            .apply()
        Log.i(TAG, "cloud base URL override set")

        return true
    }

    fun clear(context: Context) {
        context
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_BASE_URL)
            .apply()
    }

    private fun isHttpUrl(value: String): Boolean =
        value.startsWith("https://") || value.startsWith("http://")
}
