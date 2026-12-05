package com.vyzorix.capability.usb

/**
 * One attached USB device, as the app can see it through `UsbManager`.
 *
 * This is the platform's view, not a parsed descriptor: `vendorId`/`productId`
 * identify the device, and the string fields are whatever the device reports (and
 * may be empty). Nothing here needs a permission to read — `serial` is the
 * exception and is only populated once permission is held.
 */
data class UsbDeviceInfo(
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val productName: String,
    val manufacturerName: String,
    val serial: String,
    val interfaceCount: Int,
    val hasPermission: Boolean,
    /** Friendly name from [UsbDeviceCatalog]; never empty. */
    val label: String = "",
    /**
     * The kernel driver expected to hold this device, or empty.
     *
     * A non-empty value is the warning that `claimInterface` will fail: the driver
     * already owns the interface and an unrooted app cannot detach it.
     */
    val kernelDriver: String = "",
)

/**
 * The seam over `UsbManager`.
 *
 * `UsbManager` is a final Android class, so the broker cannot be unit-tested
 * against it directly. This interface is the whole surface the broker needs, and
 * a fake implementation drives the tests — the same shape `PtySessionPort` uses
 * for the terminal. The real implementation is the only place that touches the
 * framework.
 */
interface UsbHost {
    /** Every attached device, permission state included. Never throws. */
    fun devices(): List<UsbDeviceInfo>

    /**
     * Opens [name] and returns its file descriptor, or a negative value on failure
     * (no such device, or permission not held).
     *
     * The fd is what the capability model hands to the container; `openDevice`
     * requires the permission to have been granted first.
     */
    fun open(name: String): Int

    /** Closes a device previously opened with [open]. Idempotent. */
    fun close(name: String)

    // --- Hardware operations -------------------------------------------------
    //
    // Defaulted to UNSUPPORTED rather than abstract so a test fake only implements
    // what it exercises. The real host implements all of them; a fake that does not
    // gets a truthful "this host cannot drive hardware" instead of a crash.

    /** Claims [interfaceId] on [name]. [force] detaches a kernel driver (needs root). */
    fun claim(
        name: String,
        interfaceId: Int,
        force: Boolean,
    ): UsbResult<Unit> = unsupported()

    /** Releases a claimed interface. Idempotent. */
    fun release(
        name: String,
        interfaceId: Int,
    ): UsbResult<Unit> = unsupported()

    /**
     * One control transfer. [data] is the OUT payload, or the buffer size for an IN
     * transfer (see [UsbControlSpec]).
     */
    fun control(
        name: String,
        spec: UsbControlSpec,
    ): UsbResult<ByteArray> = unsupported()

    /** One bulk transfer. [length] caps an IN read; ignored for OUT. */
    fun bulk(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = unsupported()

    /** One interrupt transfer. Same shape as [bulk]. */
    fun interrupt(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> = unsupported()

    /** The device's configuration tree, as JSON. */
    fun descriptors(name: String): UsbResult<String> = unsupported()

    /** Hot-plug events with `seq > sinceSeq`, oldest first. */
    fun events(sinceSeq: Long): List<UsbEvent> = emptyList()

    /** The highest hot-plug sequence number seen, or 0. */
    fun generation(): Long = 0
}

/** Everything a control transfer needs. Grouped so the API layer parses once. */
data class UsbControlSpec(
    /** `UsbConstants.USB_DIR_IN`/`OUT` | `USB_TYPE_*` | `USB_RECIPIENT_*`. */
    val requestType: Int,
    val request: Int,
    val value: Int,
    val index: Int,
    /** OUT payload, or a zeroed buffer of the IN size. */
    val data: ByteArray,
    /** Bytes to read back for an IN transfer; ignored for OUT. */
    val length: Int,
    val timeoutMs: Int,
)

private fun <T> unsupported(): UsbResult<T> =
    UsbResult.Err(
        UsbError(
            UsbError.Kind.UNSUPPORTED,
            "this usb host does not implement hardware operations",
        ),
    )
