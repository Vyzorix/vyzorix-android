package com.vyzorix.agent

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.vyzorix.service.DeviceNotification
import com.vyzorix.service.VyzorixForegroundService

/**
 * After an update, post the start state immediately.
 *
 * An update resets component state and some OEMs drop the accessibility grant, and
 * the "Allow restricted settings" switch can take a long time to appear. Neither is
 * a reason to leave the agent idle: the start action is a notification action, which
 * is a user gesture the platform allows regardless of the accessibility service, so
 * the notification is posted now and the grant can be enabled whenever the OS offers
 * it. The grant only hides the launcher icon.
 *
 * There is no receiver for a first install (Android does not broadcast one to the
 * app itself); the launcher hop posts the same state, so a fresh sideload reaches it
 * as soon as the app is opened.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        // The update resets the alias; restore the reachable state before anything
        // else, so the app can be opened again if the agent never starts.
        LauncherIcon.setHidden(context, hidden = false)

        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        if (VyzorixForegroundService.isRunning()) return

        DeviceNotification(context).needsStart(
            accessibility = !LauncherIcon.isArmed(context),
            permissionsAction = permissionsAction(context),
        )
    }

    /**
     * The "Grant permissions" action, when a runtime grant the agent needs is missing.
     *
     * A device started from the notification never opens the launcher, so the runtime
     * dialogs the launcher would show never appear; location and the other dangerous
     * APIs stay denied forever. The action opens the launcher in its permissions-only
     * mode, which asks for the same list and then finishes.
     */
    private fun permissionsAction(context: Context): Notification.Action? {
        if (RuntimePermissions.missing(context).isEmpty()) return null

        val intent =
            Intent(context, LaunchActivity::class.java)
                .putExtra(LaunchActivity.EXTRA_PERMISSIONS_ONLY, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pending = PendingIntent.getActivity(context, PERMISSIONS_REQUEST_CODE, intent, flags)

        return Notification.Action.Builder(null, "Grant permissions", pending).build()
    }

    private companion object {
        const val PERMISSIONS_REQUEST_CODE = 6
    }
}
