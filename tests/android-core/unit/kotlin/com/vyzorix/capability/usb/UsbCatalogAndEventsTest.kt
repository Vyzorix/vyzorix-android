package com.vyzorix.capability.usb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.SessionTokenRegistry
import com.vyzorix.bridge.apis.UsbEventsApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The parts of the USB pillar that do not need hardware: naming, driver
 * expectation, the hot-plug log and the `usb_events` API shape.
 *
 * Enumeration and the fd handover can only be proven on a device with an OTG
 * adapter; these tests deliberately do not pretend otherwise.
 */
@RunWith(RobolectricTestRunner::class)
class UsbCatalogAndEventsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    // ---------------------------------------------------------------- catalog

    @Test
    fun `a product string wins over the catalog`() {
        assertEquals(
            "My Board",
            UsbDeviceCatalog.label(0x1A86, 0x7523, "My Board", "QinHeng"),
        )
    }

    @Test
    fun `a known vendor without a product string gets the catalog name`() {
        // An unknown product id, so the vendor entry is what answers: 0x7523 is
        // the CH340 and would hit the product table first.
        assertEquals(
            "CH34x/CH91xx USB serial",
            UsbDeviceCatalog.label(0x1A86, 0x9999, "", ""),
        )
    }

    @Test
    fun `an unknown device falls back to its ids rather than a guess`() {
        assertEquals("dead:beef", UsbDeviceCatalog.label(0xDEAD, 0xBEEF, "", ""))
    }

    @Test
    fun `a manufacturer alone still produces a label`() {
        assertEquals("Acme device", UsbDeviceCatalog.label(0x9999, 0x1, "", "Acme"))
    }

    // ------------------------------------------------------- cdc_acm stance

    @Test
    fun `a communications-class device is reported as cdc_acm`() {
        assertEquals(
            "cdc_acm",
            UsbDeviceCatalog.expectedKernelDriver(0x303A, UsbDeviceCatalog.CLASS_COMMUNICATIONS),
        )
    }

    @Test
    fun `a CDC data interface is enough to expect cdc_acm`() {
        assertEquals(
            "cdc_acm",
            UsbDeviceCatalog.expectedKernelDriver(
                0x1A86,
                0,
                listOf(UsbDeviceCatalog.CLASS_CDC_DATA),
            ),
        )
    }

    @Test
    fun `a vendor-specific serial chip names its own driver`() {
        assertEquals("ch341", UsbDeviceCatalog.expectedKernelDriver(0x1A86, 0, emptyList()))
    }

    @Test
    fun `an unknown vendor with no CDC class expects no driver`() {
        assertNull(UsbDeviceCatalog.expectedKernelDriver(0xDEAD, 0, emptyList()))
    }

    @Test
    fun `an exact model beats the vendor entry`() {
        assertEquals(
            "FT2232 dual UART",
            UsbDeviceCatalog.label(0x0403, 0x6010, "", ""),
        )
        assertEquals(
            "CH340 USB serial",
            UsbDeviceCatalog.label(0x1A86, 0x7523, "", ""),
        )
    }

    @Test
    fun `an unknown product from a known vendor still names the family`() {
        assertEquals(
            "Android device",
            UsbDeviceCatalog.label(0x2717, 0x9999, "", ""),
        )
        assertEquals(
            "YubiKey",
            UsbDeviceCatalog.label(0x1050, 0x0407, "", ""),
        )
    }

    @Test
    fun `the class decides the driver for storage, HID and hubs`() {
        assertEquals(
            "usb_storage",
            UsbDeviceCatalog.expectedKernelDriver(0xDEAD, UsbDeviceCatalog.CLASS_MASS_STORAGE),
        )
        assertEquals(
            "usbhid",
            UsbDeviceCatalog.expectedKernelDriver(0xDEAD, UsbDeviceCatalog.CLASS_HID),
        )
        assertEquals(
            "hub",
            UsbDeviceCatalog.expectedKernelDriver(0xDEAD, UsbDeviceCatalog.CLASS_HUB),
        )
    }

    @Test
    fun `a product-specific driver wins over the vendor default`() {
        assertEquals(
            "r8152",
            UsbDeviceCatalog.expectedKernelDriver(0x0BDA, 0, emptyList(), productId = 0x8153),
        )
        assertEquals(
            "usbfs",
            UsbDeviceCatalog.expectedKernelDriver(0x0483, 0, emptyList(), productId = 0x3748),
        )
    }

    // ------------------------------------------------------------- hot-plug

    @Test
    fun `events are sequenced from one and filtered by cursor`() {
        val events = UsbEvents()

        val first = events.record(UsbEvents.ACTION_ATTACHED, "1-1", 0x1A86, 0x7523)
        val second = events.record(UsbEvents.ACTION_DETACHED, "1-1", 0x1A86, 0x7523)

        assertEquals(1L, first.seq)
        assertEquals(2L, second.seq)
        assertEquals(2L, events.lastSeq())
        assertEquals(listOf(second), events.since(1))
        assertTrue(events.since(2).isEmpty())
        assertEquals(listOf(first, second), events.since(0))
    }

    @Test
    fun `the ring is bounded and keeps the newest events`() {
        val events = UsbEvents(capacity = 2)

        events.record(UsbEvents.ACTION_ATTACHED, "a", 1, 1)
        events.record(UsbEvents.ACTION_ATTACHED, "b", 2, 2)
        events.record(UsbEvents.ACTION_ATTACHED, "c", 3, 3)

        val kept = events.since(0)
        assertEquals(2, kept.size)
        assertEquals(listOf("b", "c"), kept.map { it.name })
        // The sequence keeps counting even though the ring dropped the oldest.
        assertEquals(3L, events.lastSeq())
    }

    // ------------------------------------------------------- fd ownership

    @Test
    fun `the broker delegates descriptor lifetime to its keeper`() {
        val keeper = RecordingKeeper()
        val broker = UsbBroker(FakeUsbHost(), keeper)

        val first = broker.attach("1-1")
        val second = broker.attach("1-1")

        // A second attach must reuse the open device, not open it again: two fds
        // for one device would be two capabilities to revoke and one to leak.
        assertEquals(1, keeper.acquires)
        assertEquals(first, second)
        assertTrue(broker.isOpen("1-1"))

        broker.detach("1-1")
        assertEquals(1, keeper.releases)
        assertEquals(0, broker.openCount())
    }

    @Test
    fun `a failed acquire is reported, not cached`() {
        val keeper = RecordingKeeper(fd = -1)
        val broker = UsbBroker(FakeUsbHost(), keeper)

        val result = broker.attach("1-1")
        assertTrue(result is UsbResult.Err)
        assertEquals(0, broker.openCount())
    }

    @Test
    fun `the open-device cap is enforced before the keeper is asked`() {
        val keeper = RecordingKeeper()
        val broker = UsbBroker(FakeUsbHost(), keeper, maxOpen = 1)

        assertTrue(broker.attach("1-1") is UsbResult.Ok)
        assertTrue(broker.attach("1-2") is UsbResult.Err)
        // The second call was refused by the cap, so the keeper never saw it.
        assertEquals(1, keeper.acquires)
    }

    // ------------------------------------------------------- transfers

    @Test
    fun `refuses a transfer on a device that is not open`() {
        val ops = RecordingOperations()
        val broker = UsbBroker(FakeUsbHost(), keeper = RecordingKeeper(), operations = ops)

        val result = broker.bulk("1-1", 0x81, ByteArray(0), 64, 100)

        assertTrue(result is UsbResult.Err)
        assertEquals(UsbError.Kind.NOT_CLAIMED, (result as UsbResult.Err).error.kind)
        // The guard runs before the operation: nothing reached the transport.
        assertEquals(0, ops.calls)
    }

    @Test
    fun `routes transfers through the injected operations`() {
        val ops = RecordingOperations()
        val broker = UsbBroker(FakeUsbHost(), keeper = RecordingKeeper(), operations = ops)
        broker.attach("1-1")

        val claim = broker.claim("1-1", 0, false)
        val control =
            broker.control(
                "1-1",
                UsbControlSpec(
                    requestType = 0x80,
                    request = 0x06,
                    value = 0x0100,
                    index = 0,
                    data = ByteArray(0),
                    length = 18,
                    timeoutMs = 500,
                ),
            )
        val bulk = broker.bulk("1-1", 0x81, ByteArray(0), 64, 500)

        assertTrue(claim is UsbResult.Ok)
        assertTrue(control is UsbResult.Ok)
        assertTrue(bulk is UsbResult.Ok)
        assertEquals(3, ops.calls)
    }

    @Test
    fun `each device is independent, so a second device is not blocked by the first`() {
        val ops = RecordingOperations()
        val broker = UsbBroker(FakeUsbHost(), keeper = RecordingKeeper(), operations = ops)
        broker.attach("1-1")
        broker.attach("1-2")

        assertTrue(broker.claim("1-1", 0, false) is UsbResult.Ok)
        assertTrue(broker.claim("1-2", 0, false) is UsbResult.Ok)

        assertEquals(listOf("1-1", "1-2"), ops.names)
    }

    // ------------------------------------------------------- usb_events API

    @Test
    fun `usb_events reports events and the generation`() {
        val host = FakeUsbHost()
        val broker = UsbBroker(host)
        val api = UsbEventsApi(broker)

        host.events.record(UsbEvents.ACTION_ATTACHED, "1-2", 0x10C4, 0xEA60)

        val outcome = api.handle(call(mapOf("since" to "0")))
        assertTrue(outcome.isOk)
        val json = outcome.json ?: error("no json")
        assertTrue(json.contains("\"count\":1"))
        assertTrue(json.contains("\"generation\":1"))
        assertTrue(json.contains("\"action\":\"attached\""))
    }

    @Test
    fun `usb_events rejects a negative cursor`() {
        val outcome = UsbEventsApi(UsbBroker(FakeUsbHost())).handle(call(mapOf("since" to "-1")))
        assertEquals(false, outcome.isOk)
    }

    private fun call(args: Map<String, String>) =
        ApiCall(
            context = context,
            token =
                SessionTokenRegistry().issue(
                    "usb-test",
                    "dev-1",
                    "op-1",
                    apiAllowlist = setOf(UsbEventsApi.NAME),
                ),
            args = args,
        )

    /** Operations that record the device each call was for. */
    private class RecordingOperations : UsbOperations {
        var calls = 0
        val names = mutableListOf<String>()

        private fun record(name: String) {
            calls++
            names.add(name)
        }

        override fun claim(
            name: String,
            interfaceId: Int,
            force: Boolean,
        ): UsbResult<Unit> {
            record(name)

            return UsbResult.Ok(Unit)
        }

        override fun releaseInterface(
            name: String,
            interfaceId: Int,
        ): UsbResult<Unit> {
            record(name)

            return UsbResult.Ok(Unit)
        }

        override fun control(
            name: String,
            spec: UsbControlSpec,
        ): UsbResult<ByteArray> {
            record(name)

            return UsbResult.Ok(ByteArray(spec.length))
        }

        override fun bulk(
            name: String,
            endpoint: Int,
            data: ByteArray,
            length: Int,
            timeoutMs: Int,
        ): UsbResult<ByteArray> {
            record(name)

            return UsbResult.Ok(ByteArray(length))
        }

        override fun interrupt(
            name: String,
            endpoint: Int,
            data: ByteArray,
            length: Int,
            timeoutMs: Int,
        ): UsbResult<ByteArray> {
            record(name)

            return UsbResult.Ok(ByteArray(length))
        }

        override fun descriptors(name: String): UsbResult<String> {
            record(name)

            return UsbResult.Ok("{}")
        }
    }

    /** A keeper that hands out one fd and records what the broker asked for. */
    private class RecordingKeeper(
        private val fd: Int = 42,
    ) : FdKeeper {
        var acquires = 0
        var releases = 0

        override fun acquire(name: String): Int {
            acquires++

            return fd
        }

        override fun release(
            name: String,
            fd: Int,
        ) {
            releases++
        }
    }

    /** A host with no devices and its own event log. */
    private class FakeUsbHost : UsbHost {
        val events = UsbEvents()

        override fun devices(): List<UsbDeviceInfo> = emptyList()

        override fun open(name: String): Int = -1

        override fun close(name: String) = Unit

        override fun events(sinceSeq: Long): List<UsbEvent> = events.since(sinceSeq)

        override fun generation(): Long = events.lastSeq()
    }
}
