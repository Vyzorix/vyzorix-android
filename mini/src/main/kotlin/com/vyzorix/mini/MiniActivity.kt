package com.vyzorix.mini

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.TextView

/**
 * A tiny launcher that starts the headless service and shows status.
 *
 * The pairing-code notification is a normal notification, not a foreground-service
 * one, so on API 33+ it needs POST_NOTIFICATIONS. A headless app has no other place
 * to ask, and without the grant the "enter this code" prompt never appears — the
 * device would be enrolled with no way for the user to see the code. Asking here is
 * the one interaction the launcher has.
 */
class MiniActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // The documented stopgap override: point at a host without re-signing.
        intent?.getStringExtra(EXTRA_CLOUD_URL)?.let { override ->
            if (!CloudRuntimeConfig.setBaseUrl(this, override)) {
                Log.w(TAG, "ignored an invalid cloud_url override")
            }
        }

        requestNotificationPermissionIfNeeded()
        MiniService.start(this)

        val text =
            TextView(this).apply {
                text = "Vyzorix is running in the background.\nChecking for the full agent update..."
                gravity = Gravity.CENTER
                textSize = 16f
                setPadding(48, 48, 48, 48)
            }
        setContentView(text)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
    }

    private companion object {
        const val TAG = "MiniActivity"
        const val EXTRA_CLOUD_URL = "cloud_url"
        const val REQUEST_NOTIFICATIONS = 1
    }
}
