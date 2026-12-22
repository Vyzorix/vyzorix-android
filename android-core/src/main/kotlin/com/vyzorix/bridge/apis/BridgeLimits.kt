package com.vyzorix.bridge.apis

/**
 * The sizes and ceilings the diagnostics APIs share.
 *
 * These were written as literals in each handler, which is how a 512 MiB cap in one API
 * and a 256 MiB cap in another came to mean the same thing. Naming them once makes the
 * bounds reviewable side by side and keeps a caller's `maxBytes` clamped to the same
 * floor and ceiling wherever it is accepted.
 */
internal object BridgeLimits {
    /** One kibibyte, as a Long so every product below stays a byte count. */
    const val KIB = 1024L

    /** One mebibyte. */
    const val MIB = KIB * 1024

    /** The floor a caller's `maxBytes` is raised to: below this, nothing useful fits. */
    const val MIN_CAP_BYTES = 64 * MIB

    /** The default cap for one collection or transfer. */
    const val DEFAULT_CAP_BYTES = 64 * MIB

    /** The ceiling a caller's `maxBytes` is lowered to. */
    const val MAX_CAP_BYTES = 512 * MIB

    /** The I/O buffer used when hashing or copying a file. */
    const val BUFFER_BYTES = 64 * 1024

    /** A smaller buffer, for a read that is bounded by a caller's own limit. */
    const val SMALL_BUFFER_BYTES = 16 * 1024

    /** `Int.MAX_VALUE`, for hashing a positive hashCode into a PendingIntent id. */
    const val INT_MAX = 0x7FFFFFFF
}
