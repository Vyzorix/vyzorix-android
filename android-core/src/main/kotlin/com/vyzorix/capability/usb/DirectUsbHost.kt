package com.vyzorix.capability.usb

import android.util.Log
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * A [UsbHost] that talks to `/dev/bus/usb` directly, for rooted devices.
 *
 * Why it exists: `UsbManager` only works when the system image has the USB host
 * HAL and declares `android.hardware.usb.host`. Some images — the emulator's
 * among them — have neither, so `getDeviceList()` is permanently empty even
 * though the kernel has enumerated devices. A rooted device can open the device
 * node itself, which is exactly what `UsbManager.openDevice()` would have done.
 *
 * ## Scope
 *
 * Enumeration, open, close and descriptors are implemented. **Transfers are not**:
 * on this path the descriptor is handed to the container, and the container's
 * libusb drives the device. Adding `USBDEVFS_*` ioctls here would duplicate
 * libusb for no benefit, and a claim made on this side would block the
 * container's own `claimInterface` — usbfs tracks claims per device, not per fd.
 *
 * ## Verification
 *
 * This is the path the USB pillar was verified on hardware through: enumeration,
 * `open()`, descriptors, attach/detach, the `SCM_RIGHTS` handover and
 * `libusb_wrap_sys_device` in the container were all exercised against real
 * `/dev/bus/usb` nodes. See `doc/USB_PILLAR.md`.
 *
 * That is why [claim], [control], [bulk] and [interrupt] report `UNSUPPORTED`
 * with a message that says where to go instead, rather than failing obscurely.
 */
class DirectUsbHost(
    private val root: String = DEFAULT_ROOT,
) : UsbHost {
    override fun devices(): List<UsbDeviceInfo> {
        val devices = mutableListOf<UsbDeviceInfo>()

        for (entry in sysfsDevices()) {
            // Root hubs are the controllers themselves, not something a user plugs in.
            if (entry.vendorId == ROOT_HUB_VENDOR) continue

            devices.add(
                UsbDeviceInfo(
                    name = entry.name,
                    vendorId = entry.vendorId,
                    productId = entry.productId,
                    deviceClass = entry.deviceClass,
                    productName = entry.product,
                    manufacturerName = entry.manufacturer,
                    serial = entry.serial,
                    interfaceCount = entry.interfaceCount,
                    hasPermission = nodeFor(entry.name)?.canRead() == true,
                    label =
                        UsbDeviceCatalog.label(
                            entry.vendorId,
                            entry.productId,
                            entry.product,
                            entry.manufacturer,
                        ),
                    kernelDriver =
                        UsbDeviceCatalog
                            .expectedKernelDriver(
                                entry.vendorId,
                                entry.deviceClass,
                                emptyList(),
                                entry.productId,
                            ).orEmpty(),
                ),
            )
        }

        return devices
    }

    override fun open(name: String): Int {
        val node = nodeFor(name) ?: return NO_FD

        return try {
            // Read-write is what libusb needs. `detachFd` transfers ownership of the
            // descriptor to us, which is what `close()` releases.
            val pfd =
                android.os.ParcelFileDescriptor.open(
                    java.io.File(node.path),
                    android.os.ParcelFileDescriptor.MODE_READ_WRITE,
                )
            val fd = pfd.detachFd()

            openFds[name] = fd
            fd
        } catch (t: Throwable) {
            Log.w(TAG, "could not open ${node.path}", t)

            NO_FD
        }
    }

    override fun close(name: String) {
        val fd = openFds.remove(name) ?: return
        // adoptFd takes ownership, so close() is what actually releases the fd.
        runCatching {
            android.os.ParcelFileDescriptor
                .adoptFd(fd)
                .close()
        }
    }

    override fun descriptors(name: String): UsbResult<String> {
        val entry =
            sysfsDevices().firstOrNull { it.name == name }
                ?: return UsbResult.Err(UsbError(UsbError.Kind.NO_SUCH_DEVICE, name))

        return UsbResult.Ok(
            (
                JSONObject()
                    .put("name", entry.name)
                    .put("vendorId", entry.vendorId)
                    .put("productId", entry.productId)
                    .put("deviceClass", entry.deviceClass)
                    .put("manufacturer", entry.manufacturer)
                    .put("product", entry.product)
                    .put("serial", entry.serial)
                    .put("busnum", entry.bus)
                    .put("devnum", entry.device)
                    .put("interfaces", entry.interfaceCount)
                    // Deliberately not the endpoint tree: this path hands the fd to
                    // libusb, which reads the descriptors itself.
                    .put("configurations", JSONArray())
                    .put("source", "sysfs")
            ).toString(),
        )
    }

    // --- Not supported on this path -----------------------------------------

    override fun claim(
        name: String,
        interfaceId: Int,
        force: Boolean,
    ): UsbResult<Unit> = useTheFd()

    override fun release(
        name: String,
        interfaceId: Int,
    ): UsbResult<Unit> = useTheFd()

    override fun control(
        name: String,
        spec: UsbControlSpec,
    ): UsbResult<ByteArray> = useTheFd()

    override fun bulk(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = useTheFd()

    override fun interrupt(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = useTheFd()

    private fun <T> useTheFd(): UsbResult<T> =
        UsbResult.Err(
            UsbError(
                UsbError.Kind.UNSUPPORTED,
                "direct-node mode hands the fd to the container: use libusb there for " +
                    "transfers, not this API",
            ),
        )

    // --- sysfs ---------------------------------------------------------------

    private data class Entry(
        val name: String,
        val bus: Int,
        val device: Int,
        val vendorId: Int,
        val productId: Int,
        val deviceClass: Int,
        val manufacturer: String,
        val product: String,
        val serial: String,
        val interfaceCount: Int,
    )

    private fun sysfsDevices(): List<Entry> {
        val base = File("$root/../sys/bus/usb/devices").let { if (it.exists()) it else File(SYSFS) }
        val entries = base.listFiles() ?: return emptyList()

        return entries.mapNotNull { dir ->
            // Interface directories are named `1-2:1.0`; only devices carry idVendor.
            val vendor = readInt(dir, "idVendor") ?: return@mapNotNull null
            val product = readInt(dir, "idProduct") ?: 0
            val bus = readInt(dir, "busnum") ?: return@mapNotNull null
            val device = readInt(dir, "devnum") ?: return@mapNotNull null

            Entry(
                name = "%03d/%03d".format(bus, device),
                bus = bus,
                device = device,
                vendorId = vendor,
                productId = product,
                deviceClass = readInt(dir, "bDeviceClass") ?: 0,
                manufacturer = readString(dir, "manufacturer").orEmpty(),
                product = readString(dir, "product").orEmpty(),
                serial = readString(dir, "serial").orEmpty(),
                // Interface directories live beside the device dir (`1-2:1.0`),
                // not inside it.
                interfaceCount =
                    base.listFiles()?.count { it.name.startsWith("${dir.name}:") } ?: 0,
            )
        }
    }

    private fun readString(
        dir: File,
        name: String,
    ): String? =
        runCatching { File(dir, name).readText().trim() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }

    private fun readInt(
        dir: File,
        name: String,
    ): Int? = readString(dir, name)?.toIntOrNull(16) ?: readString(dir, name)?.toIntOrNull()

    private fun nodeFor(name: String): File? {
        val parts = name.split('/')
        if (parts.size != 2) return null

        return File("$DEV_ROOT/${parts[0]}/${parts[1]}").takeIf { it.exists() }
    }

    /** Open descriptors, so [close] can release them. */
    private val openFds = mutableMapOf<String, Int>()

    companion object {
        private const val TAG = "DirectUsbHost"
        private const val DEFAULT_ROOT = "/dev/bus/usb"
        private const val DEV_ROOT = "/dev/bus/usb"
        private const val SYSFS = "/sys/bus/usb/devices"
        private const val ROOT_HUB_VENDOR = 0x1D6B
        private const val NO_FD = -1
    }
}

/**
 * Which host to use.
 *
 * `UsbManager` when the image supports host mode; otherwise the direct node, if
 * this process can read it (rooted). A device with neither gets the UsbManager
 * host, whose empty list is the truthful answer.
 */
object UsbHosts {
    fun forContext(
        context: android.content.Context,
        events: UsbEvents = UsbEvents(),
    ): UsbHost {
        val usbManagerHost = AndroidUsbHost(context, events)
        if (usbManagerHost.devices().isNotEmpty()) return usbManagerHost

        val direct = DirectUsbHost()
        val directDevices = direct.devices()

        return if (directDevices.isNotEmpty()) {
            android.util.Log.i(
                "UsbHosts",
                "usb.host is unavailable; using direct nodes for ${directDevices.size} device(s)",
            )

            direct
        } else {
            usbManagerHost
        }
    }
}
