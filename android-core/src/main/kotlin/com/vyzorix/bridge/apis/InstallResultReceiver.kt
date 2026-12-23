package com.vyzorix.bridge.apis

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import org.json.JSONObject

/**
 * Receives the outcome of a [PackageInstallApi] session and keeps the last one.
 *
 * `PackageInstaller.commit` answers through the `PendingIntent` it was given, not
 * through a return value, and only after the platform's dialog is answered — so an
 * install is asynchronous by construction. This receiver is where that answer lands.
 *
 * The last outcome is held in memory and reported by `package_install`
 * `action=sessions`, which is what makes a `pending_user` answer actionable: the
 * caller can come back and ask how it ended instead of watching the device. It is
 * deliberately *not* persisted — the package table is the durable truth, and a stale
 * record of a previous boot would be worse than no record.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val sessionId = intent.getIntExtra(EXTRA_SESSION, -1)

        if (intent.action == ACTION_DECLINE) {
            decline(context, sessionId)

            return
        }

        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        last =
            JSONObject()
                .put("sessionId", sessionId)
                .put("status", status)
                .put("statusName", statusName(status))
                .put("message", message ?: JSONObject.NULL)

        // The confirmation notification is ongoing, so nothing else removes it: once the
        // session has ended — installed or refused — leaving it on screen would offer a
        // tap that can only fail.
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            InstallNotification.cancel(context, sessionId)
        }

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "session $sessionId installed")

            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // The platform hands back the intent that shows its dialog. A
                // background start of it is dropped, so it goes into an ongoing
                // notification the user taps instead — see InstallNotification.
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm == null) {
                    Log.w(TAG, "session $sessionId is pending but carries no dialog")
                } else {
                    InstallNotification.post(
                        context = context,
                        sessionId = sessionId,
                        packageName = intent.getStringExtra(EXTRA_PACKAGE).orEmpty(),
                        label = intent.getStringExtra(EXTRA_LABEL).orEmpty(),
                        confirm = confirm,
                    )
                }
            }

            else -> Log.w(TAG, "session $sessionId failed (${statusName(status)}): $message")
        }
    }

    /**
     * The user said no. Abandoning is the only way to release the session; leaving it
     * open would keep the package manager holding the reserved size until it expires.
     */
    private fun decline(
        context: Context,
        sessionId: Int,
    ) {
        InstallNotification.cancel(context, sessionId)

        last =
            JSONObject()
                .put("sessionId", sessionId)
                .put("status", PackageInstaller.STATUS_FAILURE_ABORTED)
                .put("statusName", "declined")
                .put("message", "declined on the device")

        runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
            .onFailure { Log.w(TAG, "could not abandon session $sessionId", it) }
    }

    private fun statusName(status: Int): String =
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> "success"
            PackageInstaller.STATUS_FAILURE -> "failure"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "blocked"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "aborted"
            PackageInstaller.STATUS_FAILURE_INVALID -> "invalid"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "conflict"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "storage"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "incompatible"
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "pending_user_action"
            else -> "unknown"
        }

    companion object {
        const val EXTRA_SESSION = "com.vyzorix.install.session"
        const val EXTRA_PACKAGE = "com.vyzorix.install.package"
        const val EXTRA_LABEL = "com.vyzorix.install.label"
        const val ACTION_DECLINE = "com.vyzorix.install.DECLINE"
        private const val TAG = "VyzorixInstall"

        @Volatile
        private var last: JSONObject? = null

        /** The most recent outcome, or null when no session has finished this run. */
        fun lastResult(): JSONObject? = last
    }
}
