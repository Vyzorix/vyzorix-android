package com.vyzorix.screens

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The root probe answers "can I actually escalate", not "is there a file called su".
 *
 * The distinction is the whole tier model: a `userdebug` build ships
 * `/system/xbin/su` that SELinux refuses to execute, and an existence check then
 * reports tier 3 on a device where every root-only command fails. That is exactly
 * what happened on the API 28 emulator, where `app_launch` tried the shell and
 * returned `launch_failed` instead of `pending_user`.
 */
class RootProbeTest {
    @Test
    fun `a missing binary is not root`() {
        assertFalse(RootProbe.canEscalate("/nonexistent/su"))
    }

    @Test
    fun `a file that cannot execute is not root`() {
        val file = File.createTempFile("vyzorix-su", ".bin")
        file.writeText("#!/bin/sh\necho uid=0\n")
        file.setExecutable(false)
        file.deleteOnExit()

        assertFalse(RootProbe.canEscalate(file.absolutePath))
    }

    @Test
    fun `an escalating binary is root and a non-escalating one is not`() {
        val root = File.createTempFile("vyzorix-su-root", ".sh")
        root.writeText("#!/bin/sh\necho 'uid=0(root) gid=0(root)'\n")
        root.setExecutable(true)
        root.deleteOnExit()

        val notRoot = File.createTempFile("vyzorix-su-user", ".sh")
        notRoot.writeText("#!/bin/sh\necho 'uid=1000(shell)'\n")
        notRoot.setExecutable(true)
        notRoot.deleteOnExit()

        assertTrue(RootProbe.canEscalate(root.absolutePath))
        assertFalse(RootProbe.canEscalate(notRoot.absolutePath))
    }
}
