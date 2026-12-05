package com.vyzorix.agent.firebase

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.vyzorix.agent.BuildConfig
import com.vyzorix.connector.CloudConnectionFactory
import com.vyzorix.connector.command.CommandDispatcher
import com.vyzorix.connector.config.PinnedServerKeys

/**
 * The push half of the command plane.
 *
 * A preset pushed over FCM arrives here as a data message carrying a signed frame.
 * The frame is handed to the same [CommandDispatcher] the WebSocket uses, so the
 * signature check and the executors are identical on both transports — a push is not
 * a second, weaker way to command a device.
 *
 * `onNewToken` uploads the refresh so the server always holds a token that works.
 * Firebase rotates tokens without asking, and a stale token means every push fails
 * silently.
 */
class VyzorixMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        Log.i(TAG, "fcm token refreshed")

        val api = SignedDeviceApi(this)
        val uploaded = api.uploadFcmToken(token)

        VyzorixFirebase.event("fcm_token_refreshed", mapOf("uploaded" to uploaded.toString()))

        if (!uploaded) {
            Log.w(TAG, "fcm token upload failed; will retry on next refresh")
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val action = data["action"].orEmpty()

        VyzorixFirebase.event("fcm_message", mapOf("action" to action))

        if (action != ACTION_PRESET_COMMAND) {
            Log.d(TAG, "ignoring fcm message with action=$action")

            return
        }

        val frame = data["frame"]
        if (frame.isNullOrEmpty()) {
            Log.w(TAG, "preset push has no frame")

            return
        }

        val dispatcher = dispatcher() ?: return

        when (val handled = dispatcher.handle(frame)) {
            is CommandDispatcher.Handled.Result -> {
                val result = handled.result
                val reported =
                    SignedDeviceApi(this)
                        .reportResult(result.dispatchId, result.success, result.output)

                VyzorixFirebase.event(
                    "preset_command_result",
                    mapOf(
                        "dispatchId" to result.dispatchId,
                        "success" to result.success.toString(),
                        "reported" to reported.toString(),
                    ),
                )

                Log.i(
                    TAG,
                    "preset ${result.dispatchId} success=${result.success} reported=$reported",
                )
            }

            is CommandDispatcher.Handled.Dropped ->
                Log.w(TAG, "dropped push frame: ${handled.reason}")
            is CommandDispatcher.Handled.Config -> Log.d(TAG, "config frame over fcm; ignored")
            is CommandDispatcher.Handled.Ignored ->
                Log.d(TAG, "ignored push frame: ${handled.reason}")
        }
    }

    @Suppress("SwallowedException")
    private fun dispatcher(): CommandDispatcher? {
        val pem = BuildConfig.SERVER_PUBLIC_KEY
        if (pem.isEmpty()) {
            Log.w(TAG, "no pinned server key in this build; cannot verify pushes")

            return null
        }

        return try {
            CommandDispatcher(
                deviceId = AppIdentity.uuid(this),
                pinnedServerKeys = PinnedServerKeys.parse(pem),
                executors = CloudConnectionFactory.commandExecutors(this),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "could not build the command dispatcher", t)

            null
        }
    }

    private companion object {
        const val TAG = "VyzorixMessaging"
        const val ACTION_PRESET_COMMAND = "PRESET_COMMAND"
    }
}
