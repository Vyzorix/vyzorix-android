package com.vyzorix.mini

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the mini agent after a reboot. */
class MiniBootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            MiniService.start(context)
        }
    }
}
