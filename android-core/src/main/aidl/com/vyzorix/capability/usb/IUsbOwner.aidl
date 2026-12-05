// The USB owner process contract.
//
// Only the *descriptor* has to outlive the foreground service: enumeration and
// hot-plug are cheap and can be redone, but an fd is a capability that must
// survive the process that opened it, or a kill silently revokes the container's
// access to a device the user plugged in.
//
// ParcelFileDescriptor is the transport because Binder already knows how to move
// one: the receiver gets its own duplicate and closing it is a local decision.
package com.vyzorix.capability.usb;

import android.os.ParcelFileDescriptor;

interface IUsbOwner {
    /**
     * Opens [name], or returns a duplicate of the descriptor already held for it.
     *
     * Idempotent on purpose: a restarted foreground service asks again, and it must
     * get the same device back rather than a second open that the first holder
     * cannot revoke.
     */
    ParcelFileDescriptor openDevice(String name);

    /** Closes and forgets [name]. Idempotent. */
    void closeDevice(String name);

    /** True when the owner still holds [name]. */
    boolean isOpen(String name);

    /** How many devices the owner holds, for the broker's cap. */
    int openCount();

    /**
     * Runs one hardware operation where the connection lives.
     *
     * One entry point rather than six methods: the arguments are already strings on
     * the bridge, and a JSON envelope lets the owner grow operations without an
     * AIDL change. [op] is one of claim/release/control/bulk/interrupt/descriptors.
     * Returns a [UsbEnvelope] JSON string.
     */
    String transfer(String name, String op, String argsJson);
}
