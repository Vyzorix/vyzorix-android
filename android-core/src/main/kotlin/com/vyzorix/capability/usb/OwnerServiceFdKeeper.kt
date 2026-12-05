package com.vyzorix.capability.usb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Base64
import android.util.Log
import com.vyzorix.capability.NativePty
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Routes descriptors and transfers to the `:usb` owner process, with a coherent
 * fallback to this process when the owner cannot be reached.
 *
 * ## Why the fallback has to be *per device*
 *
 * A `UsbDeviceConnection` belongs to the process that opened it. If binding fails
 * and the device is opened here, a transfer forwarded to the owner would fail with
 * "not open" — the fd would work while every operation on it failed, which is the
 * worst kind of half-working state. So each device records where it was opened and
 * every operation for that device goes to the same place.
 *
 * ## Why binding failures are cached
 *
 * Binding is attempted once and, on failure, suppressed for [RETRY_AFTER_MS]. Without
 * the suppression every call would pay the full [timeoutMs] wait again — a device
 * with a broken owner would appear to hang for two seconds per operation instead of
 * degrading immediately.
 */
class OwnerServiceFdKeeper(
    private val context: Context,
    private val host: UsbHost,
    private val timeoutMs: Long = BIND_TIMEOUT_MS,
) : FdKeeper,
    UsbOperations {
    private val localKeeper = HostFdKeeper(host)
    private val localOperations = LocalUsbOperations(host)

    /** Devices that were opened in this process because the owner was unavailable. */
    private val localDevices = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var owner: IUsbOwner? = null

    @Volatile
    private var binding = false

    /** While now < this, the owner is known to be unavailable and is not retried. */
    @Volatile
    private var ownerDownUntilMs = 0L

    private val ready = CountDownLatch(1)

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                service: IBinder?,
            ) {
                owner = IUsbOwner.Stub.asInterface(service)
                ownerDownUntilMs = 0L
                ready.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // The owner was killed; the descriptors it held died with it. The
                // next call rebinds, and a device opened here stays local.
                owner = null
                Log.w(TAG, "usb owner disconnected")
            }
        }

    /**
     * Binds the owner ahead of the first API call.
     *
     * Called from the service on startup, on its own thread: the first `usb_*` call
     * should not pay a cold process start, and a failed warm-up is harmless because
     * every call retries (after [RETRY_AFTER_MS]).
     */
    fun warmUp() {
        Thread({ service() }, "usb-owner-warmup").apply {
            isDaemon = true
            start()
        }
    }

    private fun service(): IUsbOwner? {
        owner?.let { return it }

        val now = System.currentTimeMillis()
        if (now < ownerDownUntilMs) return null

        synchronized(this) {
            owner?.let { return it }

            if (!binding) {
                binding = true
                val bound =
                    runCatching {
                        context.bindService(
                            Intent(context, UsbOwnerService::class.java),
                            connection,
                            Context.BIND_AUTO_CREATE,
                        )
                    }.getOrElse {
                        Log.w(TAG, "could not bind the usb owner", it)

                        false
                    }

                if (!bound) {
                    ownerDownUntilMs = now + RETRY_AFTER_MS

                    return null
                }
            }
        }

        runCatching { ready.await(timeoutMs, TimeUnit.MILLISECONDS) }

        if (owner == null) ownerDownUntilMs = System.currentTimeMillis() + RETRY_AFTER_MS

        return owner
    }

    // --- FdKeeper -----------------------------------------------------------

    override fun acquire(name: String): Int {
        val svc =
            service() ?: run {
                Log.w(TAG, "usb owner unavailable; opening $name in-process")

                localDevices.add(name)

                return localKeeper.acquire(name)
            }

        return runCatching { svc.openDevice(name)?.detachFd() ?: -1 }
            .onFailure { Log.w(TAG, "owner open failed for $name", it) }
            .getOrDefault(-1)
    }

    override fun release(
        name: String,
        fd: Int,
    ) {
        if (localDevices.remove(name)) {
            localKeeper.release(name, fd)

            return
        }

        val svc =
            owner ?: run {
                // Owner gone: the fd it handed us is still ours to close.
                runCatching { NativePty.closeFd(fd) }

                return
            }

        runCatching { svc.closeDevice(name) }
        runCatching { NativePty.closeFd(fd) }
    }

    // --- UsbOperations: per-device routing ----------------------------------

    private fun local(name: String): Boolean = localDevices.contains(name)

    override fun claim(
        name: String,
        interfaceId: Int,
        force: Boolean,
    ): UsbResult<Unit> =
        if (local(name)) {
            localOperations.claim(name, interfaceId, force)
        } else {
            forwardUnit(
                name,
                UsbOperationRunner.CLAIM,
                JSONObject().put("interfaceId", interfaceId).put("force", force),
            )
        }

    override fun releaseInterface(
        name: String,
        interfaceId: Int,
    ): UsbResult<Unit> =
        if (local(name)) {
            localOperations.releaseInterface(name, interfaceId)
        } else {
            forwardUnit(
                name,
                UsbOperationRunner.RELEASE,
                JSONObject().put("interfaceId", interfaceId),
            )
        }

    override fun control(
        name: String,
        spec: UsbControlSpec,
    ): UsbResult<ByteArray> =
        if (local(name)) {
            localOperations.control(name, spec)
        } else {
            forwardBytes(
                name,
                UsbOperationRunner.CONTROL,
                JSONObject()
                    .put("requestType", spec.requestType)
                    .put("request", spec.request)
                    .put("value", spec.value)
                    .put("index", spec.index)
                    .put("data", Base64.encodeToString(spec.data, Base64.NO_WRAP))
                    .put("length", spec.length)
                    .put("timeoutMs", spec.timeoutMs),
            )
        }

    override fun bulk(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> =
        if (local(name)) {
            localOperations.bulk(name, endpoint, data, length, timeoutMs)
        } else {
            forwardBytes(
                name,
                UsbOperationRunner.BULK,
                JSONObject()
                    .put("endpoint", endpoint)
                    .put("data", Base64.encodeToString(data, Base64.NO_WRAP))
                    .put("length", length)
                    .put("timeoutMs", timeoutMs),
            )
        }

    override fun interrupt(
        name: String,
        endpoint: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): UsbResult<ByteArray> =
        if (local(name)) {
            localOperations.interrupt(name, endpoint, data, length, timeoutMs)
        } else {
            forwardBytes(
                name,
                UsbOperationRunner.INTERRUPT,
                JSONObject()
                    .put("endpoint", endpoint)
                    .put("data", Base64.encodeToString(data, Base64.NO_WRAP))
                    .put("length", length)
                    .put("timeoutMs", timeoutMs),
            )
        }

    override fun descriptors(name: String): UsbResult<String> {
        if (local(name)) return localOperations.descriptors(name)

        val svc = service() ?: return ownerUnavailable()

        return runCatching {
            val reply =
                UsbEnvelope.parse(svc.transfer(name, UsbOperationRunner.DESCRIPTORS, "{}"))
            when (reply) {
                is UsbResult.Ok ->
                    reply.value.text?.let { UsbResult.Ok(it) }
                        ?: UsbResult.Err(UsbError(UsbError.Kind.INTERNAL, "owner returned no text"))

                is UsbResult.Err -> reply
            }
        }.getOrElse { UsbResult.Err(UsbError(UsbError.Kind.INTERNAL, it.message.orEmpty())) }
    }

    // --- forwarding ---------------------------------------------------------

    private fun forwardUnit(
        name: String,
        op: String,
        args: JSONObject,
    ): UsbResult<Unit> {
        val svc = service() ?: return ownerUnavailable()

        return runCatching {
            when (val reply = UsbEnvelope.parse(svc.transfer(name, op, args.toString()))) {
                is UsbResult.Ok -> UsbResult.Ok(Unit)
                is UsbResult.Err -> reply
            }
        }.getOrElse { UsbResult.Err(UsbError(UsbError.Kind.INTERNAL, it.message.orEmpty())) }
    }

    private fun forwardBytes(
        name: String,
        op: String,
        args: JSONObject,
    ): UsbResult<ByteArray> {
        val svc = service() ?: return ownerUnavailable()

        return runCatching {
            when (val reply = UsbEnvelope.parse(svc.transfer(name, op, args.toString()))) {
                is UsbResult.Ok ->
                    reply.value.data?.let { UsbResult.Ok(it) }
                        ?: UsbResult.Err(
                            UsbError(UsbError.Kind.INTERNAL, "owner returned no bytes"),
                        )

                is UsbResult.Err -> reply
            }
        }.getOrElse { UsbResult.Err(UsbError(UsbError.Kind.INTERNAL, it.message.orEmpty())) }
    }

    private fun <T> ownerUnavailable(): UsbResult<T> =
        UsbResult.Err(
            UsbError(
                UsbError.Kind.UNSUPPORTED,
                "the usb owner process is not available; hardware operations need it",
            ),
        )

    private companion object {
        const val TAG = "UsbOwnerKeeper"

        // Generous on purpose: the first bind crosses a process start, which on a
        // slow device (or an emulator without acceleration) can take seconds. A
        // short timeout does not fail loudly — it silently falls back to opening in
        // this process, and then remote-only APIs like descriptors report
        // "owner not available" while attach appears to work.
        const val BIND_TIMEOUT_MS = 10_000L

        /** How long a failed bind is remembered before it is retried. */
        const val RETRY_AFTER_MS = 30_000L
    }
}
