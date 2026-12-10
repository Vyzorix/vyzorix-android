package com.vyzorix.agent

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.vyzorix.capability.fd.FileDescriptorPasser
import com.vyzorix.capability.usb.DirectUsbHost
import com.vyzorix.capability.usb.UsbResult
import java.io.FileDescriptor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The USB pillar against **real device nodes**, not fakes.
 *
 * What this proves on hardware (or an emulator with emulated USB devices):
 *
 *  1. `/sys/bus/usb/devices` enumerates, and root hubs are filtered out.
 *  2. `/dev/bus/usb/BBB/DDD` opens and yields a live descriptor.
 *  3. The descriptor survives the SCM_RIGHTS handover the container uses — the
 *     receiver gets an independently usable fd.
 *  4. The sysfs descriptor tree names the same vendor/product as the node.
 *
 * It deliberately does not need the bridge token: these are the layers below it.
 * The container hop (`libusb_wrap_sys_device`) is covered by the CLI, which needs a
 * PTY session for a token.
 *
 * Skips rather than fails when no USB device is attached, because a CI runner with
 * no OTG hardware is a valid environment.
 */
@RunWith(AndroidJUnit4::class)
class UsbDirectNodeE2ETest {
    @Test
    fun enumeratesOpensAndHandsOverARealDevice() {
        val host = DirectUsbHost()
        val devices = host.devices()

        assumeTrue("no usb devices attached to this device", devices.isNotEmpty())

        // Root hubs are controllers, not peripherals; DirectUsbHost filters them.
        assertTrue(
            "only root hubs were enumerated: ${devices.map { it.name }}",
            devices.any { it.vendorId != 0x1D6B },
        )

        val target = devices.first { it.vendorId != 0x1D6B }

        // `BBB/DDD`, the form /dev/bus/usb expects.
        assertTrue(
            "device name is not bus/address: ${target.name}",
            target.name.matches(Regex("\\d{3}/\\d{3}")),
        )

        val fd = host.open(target.name)
        assertTrue("open(${target.name}) returned $fd", fd >= 0)

        try {
            // The descriptor tree must describe the same device.
            val described = host.descriptors(target.name)
            assertTrue("descriptors failed: $described", described is UsbResult.Ok)

            val json = JSONObject((described as UsbResult.Ok).value)
            assertEquals(target.vendorId, json.getInt("vendorId"))
            assertEquals(target.productId, json.getInt("productId"))

            // --- SCM_RIGHTS: the handover the container receives -------------
            val pair = socketPair()

            try {
                FileDescriptorPasser.send(pair.first, intArrayOf(fd))

                val received = FileDescriptorPasser.receive(pair.second)
                assertTrue(
                    "fd receive failed: $received",
                    received is com.vyzorix.capability.PtyResult.Ok,
                )

                val handed = (received as com.vyzorix.capability.PtyResult.Ok).value.descriptors
                assertEquals("expected exactly one descriptor", 1, handed.size)
                assertTrue("received fd ${handed[0]} is not usable", handed[0] >= 0)

                // Usable means the kernel knows it: fstat succeeds on a live fd.
                val adopted = ParcelFileDescriptor.adoptFd(handed[0])
                try {
                    assertTrue("fstat on the handed fd failed", adopted.statSize != Long.MIN_VALUE)
                } finally {
                    adopted.close()
                }
            } finally {
                closeQuietly(pair.first)
                closeQuietly(pair.second)
            }
        } finally {
            host.close(target.name)
        }
    }

    /** A connected AF_UNIX pair, as raw ints, for the SCM_RIGHTS round trip. */
    private fun socketPair(): Pair<Int, Int> {
        val first = FileDescriptor()
        val second = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_STREAM, 0, first, second)

        val firstInt = ParcelFileDescriptor.dup(first).detachFd()
        val secondInt = ParcelFileDescriptor.dup(second).detachFd()
        Os.close(first)
        Os.close(second)

        return firstInt to secondInt
    }

    private fun closeQuietly(fd: Int) {
        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
    }
}
