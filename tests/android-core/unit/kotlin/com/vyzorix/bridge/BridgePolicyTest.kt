package com.vyzorix.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bridge's two narrow gates, tested without a service or a device.
 *
 * The platform gate (the signature permission) cannot be tested from here — it is the
 * package manager's job — so what is tested is everything that would still have to be
 * right if that gate were misconfigured: the caller's package, the API surface, and the
 * rate limit.
 */
class BridgePolicyTest {
    @Test
    fun `only the pinned caller may call`() {
        assertNull(BridgePolicy.refuse("com.vyzorix.launchdiag", "diagnose"))
        assertNotNull(BridgePolicy.refuse("com.example.evil", "diagnose"))
        assertNotNull(BridgePolicy.refuse(null, "diagnose"))
        assertNotNull(BridgePolicy.refuse("", "diagnose"))
    }

    @Test
    fun `only the allowlisted apis are exposed`() {
        for (api in BridgePolicy.ALLOWED_APIS) {
            assertNull("$api should be allowed", BridgePolicy.refuse("com.vyzorix.launchdiag", api))
        }

        // The terminal, the container and every write surface must stay out of reach.
        for (api in listOf(
            "shell_exec",
            "transfer",
            "package_install",
            "ui_tap",
            "outbox",
            "bugreport",
        )) {
            assertNotNull(
                "$api must not be exposed",
                BridgePolicy.refuse("com.vyzorix.launchdiag", api),
            )
        }
    }

    @Test
    fun `the rate limiter allows a burst then refuses, and refills`() {
        var now = 1_000L
        val limiter = BridgeRateLimiter(now = { now }, maxCalls = 3, windowMs = 1_000L)

        assertTrue(limiter.allow("a"))
        assertTrue(limiter.allow("a"))
        assertTrue(limiter.allow("a"))
        assertFalse(limiter.allow("a"))

        // A different caller has its own budget.
        assertTrue(limiter.allow("b"))

        now += 1_001L
        assertTrue("the window should have slid", limiter.allow("a"))
    }

    @Test
    fun `the component name matches the manifest`() {
        assertEquals("com.vyzorix.agent/com.vyzorix.bridge.BridgeService", BridgeService.COMPONENT)
        assertEquals("com.vyzorix.agent.permission.BRIDGE", BridgeService.PERMISSION)
    }
}
