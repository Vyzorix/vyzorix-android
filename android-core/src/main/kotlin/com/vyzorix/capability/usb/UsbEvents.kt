package com.vyzorix.capability.usb

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * One attach or detach, as the platform reported it.
 *
 * [seq] is monotonic and never reused, so a client can ask for "everything after
 * 41" and miss nothing across a reconnect. The ring is bounded: a device that is
 * plugged and unplugged in a loop must not grow the process.
 */
data class UsbEvent(
    val seq: Long,
    val action: String,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val at: Long,
)

/**
 * The hot-plug log.
 *
 * `UsbManager` reports attach and detach as broadcasts; the bridge is
 * request/response, so the events are recorded here and read with `usb_events`.
 * A push frame was considered and rejected: a client that is not reading would
 * either drop events silently or force the server to buffer per connection, and
 * a poll with a sequence number is both simpler and lossless.
 */
class UsbEvents(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val ring = ArrayDeque<UsbEvent>(capacity)
    private val next = AtomicLong(1)

    /** Records an event and returns it. */
    @Synchronized
    fun record(
        action: String,
        name: String,
        vendorId: Int,
        productId: Int,
        at: Long = System.currentTimeMillis(),
    ): UsbEvent {
        val event = UsbEvent(next.getAndIncrement(), action, name, vendorId, productId, at)
        if (ring.size >= capacity) ring.removeFirst()
        ring.addLast(event)

        return event
    }

    /** Every event with `seq > sinceSeq`, oldest first. */
    @Synchronized
    fun since(sinceSeq: Long): List<UsbEvent> = ring.filter { it.seq > sinceSeq }

    /** The sequence number the next event will take, minus one. */
    fun lastSeq(): Long = next.get() - 1

    companion object {
        const val DEFAULT_CAPACITY = 64
        const val ACTION_ATTACHED = "attached"
        const val ACTION_DETACHED = "detached"
    }
}
