package com.vyzorix.screens

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The intent model on both paths: the `am` argv a tier-2 launch runs, and the
 * `Intent` a tier-1 notification carries. They must describe the same launch, or
 * the same request would behave differently on a rooted and an unrooted device.
 */
@RunWith(RobolectricTestRunner::class)
class LaunchIntentTest {
    private val intent =
        LaunchIntent(
            action = "android.intent.action.VIEW",
            categories = listOf("android.intent.category.BROWSABLE"),
            data = "https://example.com/item/1",
            extras =
                listOf(
                    IntentExtra("s", IntentExtra.Type.STRING, "text"),
                    IntentExtra("i", IntentExtra.Type.INT, "7"),
                    IntentExtra("l", IntentExtra.Type.LONG, "9000000000"),
                    IntentExtra("f", IntentExtra.Type.FLOAT, "1.5"),
                    IntentExtra("b", IntentExtra.Type.BOOL, "true"),
                    IntentExtra("u", IntentExtra.Type.URI, "https://example.com"),
                ),
            flags = 0x10000000,
        )

    @Test
    fun `am receives one typed flag per extra`() {
        assertEquals(
            listOf(
                "-a",
                "android.intent.action.VIEW",
                "-c",
                "android.intent.category.BROWSABLE",
                "-d",
                "https://example.com/item/1",
                "-f",
                "268435456",
                "--es",
                "s",
                "text",
                "--ei",
                "i",
                "7",
                "--el",
                "l",
                "9000000000",
                "--ef",
                "f",
                "1.5",
                "--ez",
                "b",
                "true",
                "--eu",
                "u",
                "https://example.com",
            ),
            intent.amArgs(),
        )
    }

    @Test
    fun `an empty intent adds no arguments`() {
        assertTrue(LaunchIntent().isEmpty)
        assertTrue(LaunchIntent().amArgs().isEmpty())
    }

    @Test
    fun `the notification intent carries the same values`() {
        val target = Intent()
        intent.applyTo(target)

        assertEquals("android.intent.action.VIEW", target.action)
        assertTrue(target.categories.contains("android.intent.category.BROWSABLE"))
        assertEquals("https://example.com/item/1", target.dataString)
        assertEquals("text", target.getStringExtra("s"))
        assertEquals(7, target.getIntExtra("i", 0))
        assertEquals(9_000_000_000L, target.getLongExtra("l", 0))
        assertEquals(1.5f, target.getFloatExtra("f", 0f), 0.001f)
        assertTrue(target.getBooleanExtra("b", false))
        @Suppress("DEPRECATION")
        val uri = target.getParcelableExtra("u") as? android.net.Uri
        assertEquals("https://example.com", uri?.toString())
        assertEquals(0x10000000, target.flags and 0x10000000)
    }

    @Test
    fun `an empty intent leaves the component alone`() {
        val target = Intent()
        LaunchIntent().applyTo(target)

        assertNull(target.action)
        assertNull(target.component)
    }
}
