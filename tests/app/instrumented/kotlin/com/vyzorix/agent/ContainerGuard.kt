package com.vyzorix.agent

import androidx.test.platform.app.InstrumentationRegistry

/**
 * True when the job running the tests declares that it does not build the container.
 *
 * The container-dependent tests wait minutes for the rootfs to appear before they
 * skip. On the emulator job that rootfs is never installed, so every one of those
 * waits burns its full timeout and the suite takes longer than the job allows. The
 * job passes `-Pandroid.testInstrumentationRunnerArguments.vyzorix.container=absent`
 * so those tests skip at once instead.
 */
fun containerDeclaredAbsent(): Boolean =
    InstrumentationRegistry.getArguments().getString("vyzorix.container") == "absent"
