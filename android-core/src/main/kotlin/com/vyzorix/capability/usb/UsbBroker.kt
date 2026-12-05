package com.vyzorix.capability.usb

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Holds open USB devices and their file descriptors.
 *
 * This is the USB twin of `PtyBroker`: it owns the one resource that matters — the
 * fd `UsbManager.openDevice()` returns — and hands a duplicate to a session, which
 * is the capability model's "the fd is the grant". A session
 * that does not hold the device's channel cannot write to it, and closing the
 * channel is what revokes access: the device's fd is closed, so nothing downstream
 * can use it.
 *
 * It talks to the platform only through [UsbHost], so the whole broker is testable
 * with a fake host and no device attached.
 */
class UsbBroker(
    private val host: UsbHost,
    /**
     * Who actually holds the descriptors. Defaults to this process; the service
     * passes an owner-process keeper so a foreground-service kill does not revoke
     * a device the container is using.
     */
    private val keeper: FdKeeper = HostFdKeeper(host),
    /**
     * Where transfers run. Defaults to this process's host; the service passes the
     * owner-process forwarder so a transfer happens next to the connection.
     */
    private val operations: UsbOperations = LocalUsbOperations(host),
    private val maxOpen: Int = DEFAULT_MAX_OPEN,
) {
    /** One open device: the platform name and the fd handed out for it. */
    private class Open(
        val name: String,
        val fd: Int,
    )

    private val open = ConcurrentHashMap<String, Open>()

    /** Every attached device, permission state included. Never throws. */
    fun devices(): List<UsbDeviceInfo> = host.devices()

    // --- Transfers ----------------------------------------------------------
    //
    // One lock per device. Two callers may drive different devices at the same
    // time (an estate supervisor usually does), but a device's endpoints are a
    // single stream and interleaving two transfers on it corrupts the protocol
    // above us. The lock is per device, not global, for exactly that reason.

    private val deviceLocks =
        ConcurrentHashMap<String, ReentrantLock>()

    private fun <T> withDevice(
        name: String,
        block: () -> UsbResult<T>,
    ): UsbResult<T> {
        if (!isOpen(name)) {
            return UsbResult.Err(UsbError(UsbError.Kind.NOT_CLAIMED, "$name is not open"))
        }

        val lock =
            deviceLocks.computeIfAbsent(name) {
                java.util.concurrent.locks
                    .ReentrantLock()
            }
        lock.lock()

        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    fun claim(
        name: String,
        interfaceId: Int,
        force: Boolean,
    ): UsbResult<Unit> = withDevice(name) { operations.claim(name, interfaceId, force) }

    fun releaseInterface(
        name: String,
        interfaceId: Int,
    ): UsbResult<Unit> = withDevice(name) { operations.releaseInterface(name, interfaceId) }

    fun control(
        name: String,
        spec: UsbControlSpec,
    ): UsbResult<ByteArray> = withDevice(name) { operations.control(name, spec) }

    fun bulk(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> =
        withDevice(name) { operations.bulk(name, endpoint, data, length, timeoutMs) }

    fun interrupt(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> =
        withDevice(name) { operations.interrupt(name, endpoint, data, length, timeoutMs) }

    /**
     * The device's descriptor tree.
     *
     * Not guarded by [withDevice]: descriptors need no open descriptor (the direct
     * path reads sysfs), and requiring one made `usb desc` fail with NOT_CLAIMED
     * until after `usb attach` — a usability trap rather than a safety property.
     * The host still rejects an unknown device.
     */
    fun descriptors(name: String): UsbResult<String> = operations.descriptors(name)

    /** Hot-plug events newer than [sinceSeq]. */
    fun events(sinceSeq: Long): List<UsbEvent> = host.events(sinceSeq)

    /** The newest hot-plug sequence number, or 0 when none has been seen. */
    fun generation(): Long = host.generation()

    /**
     * Opens the device called [name] and records its fd.
     *
     * Idempotent: a second call for an already-open device returns the existing fd
     * rather than opening again, because two fds for one device would be two
     * capabilities to revoke and one would leak.
     */
    fun attach(name: String): UsbResult<Int> {
        open[name]?.let { return UsbResult.Ok(it.fd) }

        if (open.size >= maxOpen) {
            return UsbResult.Err(
                UsbError(
                    UsbError.Kind.TOO_MANY_OPEN,
                    "already holding $maxOpen open usb device(s)",
                ),
            )
        }

        val fd = keeper.acquire(name)
        if (fd < 0) {
            return UsbResult.Err(
                UsbError(
                    UsbError.Kind.OPEN_FAILED,
                    "could not open $name (no such device, or permission not granted)",
                ),
            )
        }

        open[name] = Open(name, fd)

        return UsbResult.Ok(fd)
    }

    /**
     * Closes [name] and forgets it. Idempotent: closing a device that is not open
     * is not an error, because a session close races the device being unplugged.
     */
    fun detach(name: String): UsbResult<Unit> {
        deviceLocks.remove(name)
        val entry = open.remove(name) ?: return UsbResult.Ok(Unit)

        keeper.release(entry.name, entry.fd)

        return UsbResult.Ok(Unit)
    }

    /** True when [name] is currently open. */
    fun isOpen(name: String): Boolean = open.containsKey(name)

    /** How many devices are open. Used by the service's diagnostics. */
    fun openCount(): Int = open.size

    companion object {
        /**
         * Open devices held at once.
         *
         * A device is a phone: it has one OTG port, and a hub is unusual. Four is
         * generous enough for a hub and small enough that a leaked fd is bounded.
         */
        const val DEFAULT_MAX_OPEN = 4
    }
}
