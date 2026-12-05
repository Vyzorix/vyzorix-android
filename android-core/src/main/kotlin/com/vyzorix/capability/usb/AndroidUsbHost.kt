package com.vyzorix.capability.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log

/**
 * The real [UsbHost]: the only file that touches `UsbManager`.
 *
 * Everything here is best-effort and never throws, because a USB API that throws
 * on a device with no OTG port is worse than one that reports an empty list. The
 * broker and the handlers work against [UsbHost], so this file stays a thin
 * translation of the framework's shape into ours.
 *
 * ## What this can and cannot do unrooted
 *
 * `UsbManager.getDeviceList()` and `hasPermission()` need no permission.
 * `openDevice()` needs the app to hold the platform's USB permission for that
 * device, which the user grants through a dialog the app must request with a
 * `PendingIntent`. `openDevice()` returns null when the permission is absent —
 * so [open] reports failure rather than blocking on a dialog it cannot show from
 * a socket dispatch thread.
 *
 * `getSerialNumber()` needs the permission too, and throws without it, so [serial]
 * is guarded and empty when unavailable.
 */
class AndroidUsbHost(
    private val context: Context,
    /** Hot-plug log, shared with the broker that answers `usb_events`. */
    private val events: UsbEvents = UsbEvents(),
) : UsbHost {
    /**
     * Attach/detach broadcasts, recorded into [events].
     *
     * Registered here rather than in a service so the log is populated the moment
     * the host exists, and unregistered with the process: a receiver that outlives
     * its host would write into a dead log.
     */
    private val hotplug =
        object : BroadcastReceiver() {
            override fun onReceive(
                receiverContext: Context?,
                intent: Intent?,
            ) {
                val action =
                    when (intent?.action) {
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> UsbEvents.ACTION_ATTACHED
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> UsbEvents.ACTION_DETACHED
                        else -> return
                    }
                val device =
                    @Suppress("DEPRECATION")
                    (intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice)
                        ?: return

                events.record(action, device.deviceName, device.vendorId, device.productId)

                if (action == UsbEvents.ACTION_DETACHED) {
                    // A yanked device must not leave a stale connection behind:
                    // the next open would otherwise reuse a dead descriptor.
                    connections.remove(device.deviceName)?.let { runCatching { it.close() } }
                }
            }
        }

    init {
        runCatching {
            context.registerReceiver(
                hotplug,
                IntentFilter().apply {
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                },
            )
        }.onFailure { Log.w(TAG, "could not register the usb hot-plug receiver", it) }
    }

    override fun events(sinceSeq: Long): List<UsbEvent> = events.since(sinceSeq)

    override fun generation(): Long = events.lastSeq()

    override fun devices(): List<UsbDeviceInfo> {
        val manager = manager() ?: return emptyList()

        return try {
            manager.deviceList.map { (name, device) -> describe(manager, name, device) }
        } catch (t: Throwable) {
            // A framework failure here is reported as "no devices" rather than
            // propagated: the caller's job is to tell a user what is attached,
            // and an exception would read as a broken API.
            Log.w(TAG, "could not enumerate usb devices", t)

            emptyList()
        }
    }

    override fun open(name: String): Int {
        val manager = manager() ?: return NO_FD

        val device = manager.deviceList[name] ?: return NO_FD
        if (!manager.hasPermission(device)) {
            // The permission dialog is the app's to raise, not this call's. Opening
            // without it returns null; report that as a failed open.
            return NO_FD
        }

        return try {
            val connection = manager.openDevice(device)
            if (connection == null) {
                NO_FD
            } else {
                connections[name] = connection
                connection.fileDescriptor
            }
        } catch (t: Throwable) {
            Log.w(TAG, "could not open usb device $name", t)

            NO_FD
        }
    }

    override fun close(name: String) {
        val connection = connections.remove(name) ?: return

        try {
            connection.close()
        } catch (t: Throwable) {
            Log.w(TAG, "could not close usb device $name", t)
        }
    }

    /** The open connections, so [close] can release them. One per device name. */
    private val connections = mutableMapOf<String, android.hardware.usb.UsbDeviceConnection>()

    @Suppress("SwallowedException") // A missing USB service is reported as null.
    private fun manager(): UsbManager? =
        try {
            context.getSystemService(Context.USB_SERVICE) as? UsbManager
        } catch (t: Throwable) {
            null
        }

    @Suppress("SwallowedException") // Serial needs permission; absent is reported empty.
    private fun describe(
        manager: UsbManager,
        name: String,
        device: UsbDevice,
    ): UsbDeviceInfo {
        val serial =
            try {
                if (manager.hasPermission(device)) device.serialNumber.orEmpty() else ""
            } catch (t: Throwable) {
                ""
            }

        val productName = device.productName.orEmpty()
        val manufacturerName = device.manufacturerName.orEmpty()
        val interfaceClasses =
            (0 until device.interfaceCount).map { index ->
                @Suppress("DEPRECATION")
                device.getInterface(index).interfaceClass
            }

        return UsbDeviceInfo(
            name = name,
            vendorId = device.vendorId,
            productId = device.productId,
            deviceClass = device.deviceClass,
            productName = productName,
            manufacturerName = manufacturerName,
            serial = serial,
            interfaceCount = device.interfaceCount,
            hasPermission = manager.hasPermission(device),
            label =
                UsbDeviceCatalog.label(
                    device.vendorId,
                    device.productId,
                    productName,
                    manufacturerName,
                ),
            kernelDriver =
                UsbDeviceCatalog
                    .expectedKernelDriver(
                        device.vendorId,
                        device.deviceClass,
                        interfaceClasses,
                        device.productId,
                    ).orEmpty(),
        )
    }

    // --- Hardware operations ------------------------------------------------

    /** Interfaces this host has claimed, per device. */
    private val claimed = mutableMapOf<String, MutableSet<Int>>()

    override fun claim(
        name: String,
        interfaceId: Int,
        force: Boolean,
    ): UsbResult<Unit> {
        val device = device(name) ?: return fail(UsbError.Kind.NO_SUCH_DEVICE, name)
        val connection =
            connections[name] ?: return fail(UsbError.Kind.NOT_CLAIMED, "$name is not open")
        val iface =
            findInterface(device, interfaceId)
                ?: return fail(UsbError.Kind.INVALID_ARGS, "no interface $interfaceId on $name")

        return try {
            if (!connection.claimInterface(iface, force)) {
                // The usual cause: a kernel driver (cdc_acm) holds it. `force`
                // detaches it, which needs root.
                fail(
                    UsbError.Kind.CLAIM_FAILED,
                    "claimInterface($interfaceId) refused; a kernel driver may hold it",
                )
            } else {
                synchronized(claimed) { claimed.getOrPut(name) { mutableSetOf() }.add(interfaceId) }
                UsbResult.Ok(Unit)
            }
        } catch (t: Throwable) {
            fail(UsbError.Kind.CLAIM_FAILED, "claimInterface: ${t.message}")
        }
    }

    override fun release(
        name: String,
        interfaceId: Int,
    ): UsbResult<Unit> {
        val device = device(name) ?: return fail(UsbError.Kind.NO_SUCH_DEVICE, name)
        val connection =
            connections[name] ?: return fail(UsbError.Kind.NOT_CLAIMED, "$name is not open")
        val iface =
            findInterface(device, interfaceId)
                ?: return fail(UsbError.Kind.INVALID_ARGS, "no interface $interfaceId on $name")

        return try {
            // Idempotent: releasing an interface we do not hold is not an error,
            // because a session close races the device being unplugged.
            connection.releaseInterface(iface)
            synchronized(claimed) { claimed[name]?.remove(interfaceId) }
            UsbResult.Ok(Unit)
        } catch (t: Throwable) {
            fail(UsbError.Kind.TRANSFER_FAILED, "releaseInterface: ${t.message}")
        }
    }

    override fun control(
        name: String,
        spec: UsbControlSpec,
    ): UsbResult<ByteArray> {
        val connection =
            connections[name] ?: return fail(UsbError.Kind.NOT_CLAIMED, "$name is not open")

        return try {
            val buffer =
                if (spec.data.size >= spec.length && spec.length > 0) {
                    spec.data.copyOf()
                } else {
                    spec.data.copyOf(maxOf(spec.length, spec.data.size))
                }

            val read =
                connection.controlTransfer(
                    spec.requestType,
                    spec.request,
                    spec.value,
                    spec.index,
                    buffer,
                    spec.length,
                    spec.timeoutMs,
                )

            if (read < 0) {
                // -1 is the platform's only failure code; a timeout is the usual
                // cause, so it is named rather than collapsed into "failed".
                fail(UsbError.Kind.TIMEOUT, "controlTransfer returned $read")
            } else {
                UsbResult.Ok(buffer.copyOf(read))
            }
        } catch (t: Throwable) {
            fail(UsbError.Kind.TRANSFER_FAILED, "controlTransfer: ${t.message}")
        }
    }

    override fun bulk(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = transfer(name, endpoint, data, length, timeoutMs, interrupt = false)

    override fun interrupt(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = transfer(name, endpoint, data, length, timeoutMs, interrupt = true)

    private fun transfer(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
        interrupt: Boolean,
    ): UsbResult<ByteArray> {
        val device = device(name) ?: return fail(UsbError.Kind.NO_SUCH_DEVICE, name)
        val connection =
            connections[name] ?: return fail(UsbError.Kind.NOT_CLAIMED, "$name is not open")
        val usbEndpoint =
            findEndpoint(device, endpoint)
                ?: return fail(
                    UsbError.Kind.INVALID_ARGS,
                    "no endpoint 0x%02x on $name".format(endpoint),
                )

        return try {
            val buffer = if (data.isNotEmpty()) data.copyOf() else ByteArray(length)
            // Android has no interruptTransfer: UsbDeviceConnection exposes bulk
            // and control only. A bulk transfer on an interrupt endpoint is the
            // supported path and honours the endpoint's interval on the wire.
            val read = connection.bulkTransfer(usbEndpoint, buffer, buffer.size, timeoutMs)

            if (read < 0) {
                fail(
                    UsbError.Kind.TIMEOUT,
                    "${if (interrupt) "interrupt" else "bulk"}Transfer returned $read",
                )
            } else {
                UsbResult.Ok(buffer.copyOf(read))
            }
        } catch (t: Throwable) {
            fail(UsbError.Kind.TRANSFER_FAILED, "transfer: ${t.message}")
        }
    }

    override fun descriptors(name: String): UsbResult<String> {
        val device = device(name) ?: return fail(UsbError.Kind.NO_SUCH_DEVICE, name)

        return try {
            UsbResult.Ok(UsbDescriptors.json(device))
        } catch (t: Throwable) {
            fail(UsbError.Kind.INTERNAL, "could not describe $name: ${t.message}")
        }
    }

    private fun device(name: String): UsbDevice? = manager()?.deviceList?.get(name)

    private fun findInterface(
        device: UsbDevice,
        interfaceId: Int,
    ): UsbInterface? {
        for (configuration in 0 until device.configurationCount) {
            val config = device.getConfiguration(configuration)
            for (index in 0 until config.interfaceCount) {
                val iface = config.getInterface(index)
                if (iface.id == interfaceId) return iface
            }
        }

        return null
    }

    private fun findEndpoint(
        device: UsbDevice,
        address: Int,
    ): UsbEndpoint? {
        for (configuration in 0 until device.configurationCount) {
            val config = device.getConfiguration(configuration)
            for (index in 0 until config.interfaceCount) {
                val iface = config.getInterface(index)
                for (endpointIndex in 0 until iface.endpointCount) {
                    val endpoint = iface.getEndpoint(endpointIndex)
                    if (endpoint.address == address) return endpoint
                }
            }
        }

        return null
    }

    private fun <T> fail(
        kind: UsbError.Kind,
        detail: String,
    ): UsbResult<T> = UsbResult.Err(UsbError(kind, detail))

    private companion object {
        const val TAG = "UsbHost"

        /** No descriptor. A real fd is never negative. */
        const val NO_FD = -1
    }
}
