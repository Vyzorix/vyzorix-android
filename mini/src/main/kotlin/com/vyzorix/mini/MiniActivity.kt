package com.vyzorix.mini

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/** A tiny launcher that starts the headless service and shows status. */
class MiniActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
}
