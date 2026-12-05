package com.vyzorix.capability.usb

/** Outcome of a USB operation. Failures arrive as [Err]; nothing throws. */
sealed interface UsbResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : UsbResult<T>

    data class Err(
        val error: UsbError,
    ) : UsbResult<Nothing>
}

/** Why a USB operation failed. Mirrors `PtyError`'s shape for consistency. */
data class UsbError(
    val kind: Kind,
    val detail: String,
) {
    enum class Kind {
        /** The device is not attached, or permission for it is not held. */
        OPEN_FAILED,

        /** The open-device cap is reached. */
        TOO_MANY_OPEN,

        /** No such device by that name. */
        NO_SUCH_DEVICE,

        /** The platform has no USB service (rare; a broken image). */
        NO_USB_SERVICE,

        /** The interface is not claimed, so a transfer on it would be undefined. */
        NOT_CLAIMED,

        /** `claimInterface` failed — usually the kernel driver already holds it. */
        CLAIM_FAILED,

        /** The transfer was rejected or returned a negative count. */
        TRANSFER_FAILED,

        /** The transfer did not complete inside its timeout. */
        TIMEOUT,

        /** The platform cannot do this (no host support, unsupported endpoint type). */
        UNSUPPORTED,

        /** A required argument was missing or out of range. */
        INVALID_ARGS,

        INTERNAL,
    }

    override fun toString(): String = "${kind.name.lowercase()}: $detail"
}
