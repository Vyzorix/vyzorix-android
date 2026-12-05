package com.vyzorix.capability.usb

/**
 * Where the open descriptor actually lives.
 *
 * The broker tracks which devices it handed out; the keeper is what holds them.
 * Two implementations exist because the right answer differs by deployment:
 * [HostFdKeeper] opens in the calling process, and [OwnerServiceFdKeeper] asks the
 * `:usb` owner process so the descriptor outlives a foreground-service kill.
 */
interface FdKeeper {
    /**
     * A descriptor for [name], opening the device if this keeper does not already
     * hold it. Returns a negative value on failure.
     *
     * Implementations must be idempotent: asking twice for the same device yields a
     * duplicate of the same open, never a second open.
     */
    fun acquire(name: String): Int

    /** Releases [name] and closes [fd] where the keeper owns that copy. */
    fun release(
        name: String,
        fd: Int,
    )
}

/** Opens in this process, through [UsbHost]. The default. */
class HostFdKeeper(
    private val host: UsbHost,
) : FdKeeper {
    override fun acquire(name: String): Int = host.open(name)

    override fun release(
        name: String,
        fd: Int,
    ) {
        // The host owns the connection, and closing it is what closes the fd.
        host.close(name)
    }
}
