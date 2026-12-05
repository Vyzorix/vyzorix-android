package com.vyzorix.capability.usb

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * The USB owner: a service in its own `:usb` process that holds open descriptors.
 *
 * Why a separate process: the foreground service can be killed and restarted (a
 * crash loop, an OEM task killer, a low-memory reap). A descriptor lives in the
 * process that opened it, so if the FGS owned it a kill would silently revoke the
 * container's access to a device the user plugged in — the container's next read
 * would fail with EBADF and nothing would say why. The owner process is small and
 * has no UI, so it is a much less attractive target for a kill.
 *
 * It speaks [IUsbOwner] only: open, close, is-open, count. Enumeration and
 * hot-plug stay in the caller, because those are cheap to redo and carrying them
 * across Binder would buy nothing.
 *
 * Verified: the process runs as `com.vyzorix.agent:usb`, holds the descriptor, and
 * `usb attach` / `usb state` / `usb detach` were driven through it end to end.
 */
class UsbOwnerService : Service() {
    private lateinit var broker: UsbBroker

    /** The host that owns the connections; transfers run against it here. */
    private lateinit var operations: UsbOperations

    private val binder =
        object : IUsbOwner.Stub() {
            override fun openDevice(name: String): ParcelFileDescriptor? =
                when (val result = broker.attach(name)) {
                    is UsbResult.Ok ->
                        // Duplicate before handing out: the broker keeps its own
                        // descriptor and the caller gets an independent one. Passing
                        // the broker's fd would let the caller close it out from
                        // under the next holder. `detachFd` in the finally hands
                        // ownership back, so a failed dup cannot close it either.
                        runCatching {
                            val original = ParcelFileDescriptor.adoptFd(result.value)
                            try {
                                ParcelFileDescriptor.dup(original.fileDescriptor)
                            } finally {
                                original.detachFd()
                            }
                        }.onFailure { Log.w(TAG, "could not duplicate the fd for $name", it) }
                            .getOrNull()

                    is UsbResult.Err -> {
                        Log.w(TAG, "open $name failed: ${result.error.detail}")

                        null
                    }
                }

            override fun closeDevice(name: String) {
                broker.detach(name)
            }

            override fun isOpen(name: String): Boolean = broker.isOpen(name)

            override fun openCount(): Int = broker.openCount()

            override fun transfer(
                name: String,
                op: String,
                argsJson: String,
            ): String = UsbOperationRunner.run(operations, name, op, argsJson)
        }

    override fun onCreate() {
        super.onCreate()
        // In-process keeper: this *is* the process that holds the descriptor.
        val host = UsbHosts.forContext(this)
        broker = UsbBroker(host)
        operations = LocalUsbOperations(host)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private companion object {
        const val TAG = "UsbOwnerService"
    }
}
