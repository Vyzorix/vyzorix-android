package com.vyzorix.mini

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

private const val PADDING_PX = 48

/** A tiny launcher that starts the headless service and shows status. */
class MiniActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MiniService.start(this)

        val text =
            TextView(this).apply {
                text =
                    "Vyzorix is running in the background.\n" +
                    "Checking for the full agent update..."
                gravity = Gravity.CENTER
                textSize = 16f
                setPadding(PADDING_PX, PADDING_PX, PADDING_PX, PADDING_PX)
            }
        setContentView(text)
    }
}
