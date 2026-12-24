package com.vyzorix.agent

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import com.vyzorix.service.DeviceNotification
import com.vyzorix.service.VyzorixForegroundService

/**
 * The launcher is a one-time setup hop, not a screen.
 *
 * ## What it does
 *
 * A freshly sideloaded app has two things to grant: the runtime permissions it needs
 * (POST_NOTIFICATIONS on API 33+, and the storage permissions the container uses) and
 * the accessibility service. Neither can be granted by the app itself. Tapping the
 * launcher icon therefore asks for the runtime permissions, then opens the
 * Accessibility settings screen — and nothing else. This activity shows no UI of its
 * own, starts no container, and finishes immediately.
 *
 * ## Why the app is un-launchable
 *
 * The agent is headless: it is driven over the bridge socket and the cloud, never on
 * screen. There is no app UI to open, and opening one would be the wrong shape — a
 * device that must be "used" like an app is not an agent. So the launcher never shows
 * content, and the notification
 * ([com.vyzorix.service.DeviceNotification]) deliberately carries no content intent:
 * there is nothing to open. The only interaction the agent offers is the "Start the
 * Vyzorix" action, which starts the *service*.
 */
class LaunchActivity : Activity() {
    /** Set when the notification's "Grant permissions" action opened this activity. */
    private var permissionsOnly = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // A stopgap host can be selected without rebuilding: the launcher accepts
        // `--es cloud_url <url>` and persists it for CloudRuntimeConfig. It is gated
        // because the launcher alias is exported: ungated, any app could point the
        // agent at a server of its choosing and receive its telemetry. The pinned
        // signing key still stops that server issuing commands, but it does not keep
        // the device's data private, so the override is off unless a build opts in.
        if (BuildConfig.ALLOW_CLOUD_URL_OVERRIDE) {
            intent?.getStringExtra(EXTRA_CLOUD_URL)?.let { override ->
                if (!CloudRuntimeConfig.setBaseUrl(this, override)) {
                    Log.w(TAG, "ignored an invalid cloud_url override")
                }
            }
        }

        permissionsOnly = intent?.getBooleanExtra(EXTRA_PERMISSIONS_ONLY, false) == true

        val missing = RuntimePermissions.missing(this)
        if (missing.isNotEmpty()) {
            // Stay for the dialog; onRequestPermissionsResult continues the hop.
            requestPermissions(missing.toTypedArray(), RUNTIME_REQUEST_CODE)

            return
        }

        if (permissionsOnly) {
            finish()

            return
        }

        openAccessibilitySettingsAndFinish()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode != RUNTIME_REQUEST_CODE) return

        if (permissionsOnly) {
            // The action exists only to collect the grants; the start notification is
            // still waiting and the agent can run without the accessibility hop.
            finish()

            return
        }

        // Whether or not they were granted, continue: a refused POST_NOTIFICATIONS
        // means no notification on API 33+, which the user can fix later, and the
        // accessibility hop is still the point of this activity.
        openAccessibilitySettingsAndFinish()
    }

    private fun openAccessibilitySettingsAndFinish() {
        // The accessibility grant is not a precondition for running: the start action
        // in this notification is a user gesture, so post it now and let the user
        // start the agent even while the OS still withholds the restricted-settings
        // switch.
        if (!VyzorixForegroundService.isRunning()) {
            DeviceNotification(this).needsStart(accessibility = !LauncherIcon.isArmed(this))
        }

        val opened =
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )

                true
            }.getOrElse {
                Log.w(TAG, "could not open the accessibility settings", it)

                false
            }

        Log.i(TAG, "launcher opened accessibility settings=$opened; finishing")

        // No UI, and nothing to come back to: finish before a window is drawn. The
        // user now flips the switch, and the persistent notification takes over.
        finish()
    }

    companion object {
        private const val TAG = "LaunchActivity"
        private const val RUNTIME_REQUEST_CODE = 1
        private const val EXTRA_CLOUD_URL = "cloud_url"

        /** Opened by the start notification's "Grant permissions" action. */
        const val EXTRA_PERMISSIONS_ONLY = "permissions_only"
    }
}
