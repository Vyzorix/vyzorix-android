package com.vyzorix.container.runtime

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds the ports Wireless debugging itself advertises, without asking the user for them.
 *
 * <p>This is the part of [Shizuku](https://github.com/RikkaApps/Shizuku)'s flow worth copying: the
 * Settings dialog shows a pairing code and a port, and the port is the only thing a person has to
 * transcribe. Android publishes it under `_adb-tls-pairing._tcp` on the device's own mDNS, so the
 * port can be read from the platform instead of typed. Our previous path asked the `adb` binary in
 * the container for `adb mdns services`, which needs a working multicast socket inside proot and
 * fails exactly when the feature is needed most.
 *
 * <p>Two guards, both from Shizuku and both load-bearing here:
 *
 *  * the resolved address must be one of this device's own interface addresses, so a rogue mDNS
 *    record cannot point pairing at somebody else's adb server;
 *  * the port must be un-bindable on `127.0.0.1`, which is true exactly when something is already
 *    listening — the local adbd.
 */
object AdbMdnsDiscovery {
    const val TLS_PAIRING = "_adb-tls-pairing._tcp"
    const val TLS_CONNECT = "_adb-tls-connect._tcp"

    private const val TAG = "AdbMdns"
    private const val DEFAULT_TIMEOUT_MS = 6_000L

    /** The port [serviceType] is advertised on, or null when nothing answered in time. */
    fun port(
        context: Context,
        serviceType: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Int? {
        // getSystemService itself throws without android.permission.INTERNET — the NsdManager
        // constructor asks the service for its messenger — so even the lookup has to be inside the
        // guard. null means "fall back", and nothing here may throw instead.
        val nsd =
            runCatching { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
                ?: return null
        val found = CountDownLatch(1)
        val port = AtomicInteger(-1)
        val resolving = AtomicInteger(0)

        val discovery =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onStartDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) {
                    Log.w(TAG, "start failed for $serviceType: $errorCode")
                    found.countDown()
                }

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onStopDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) = Unit

                override fun onServiceFound(info: NsdServiceInfo) {
                    // One resolve at a time: NsdManager refuses overlapping resolves with
                    // FAILURE_ALREADY_ACTIVE, and dropping the extra service is fine.
                    if (resolving.incrementAndGet() > 1) {
                        return
                    }
                    try {
                        nsd.resolveService(
                            info,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(
                                    info: NsdServiceInfo,
                                    errorCode: Int,
                                ) {
                                    resolving.decrementAndGet()
                                }

                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    resolving.decrementAndGet()
                                    if (isLocal(info) && isListening(info.port) && port.get() < 0) {
                                        port.set(info.port)
                                        found.countDown()
                                    }
                                }
                            },
                        )
                    } catch (t: Throwable) {
                        resolving.decrementAndGet()
                        Log.w(TAG, "resolve refused", t)
                    }
                }

                override fun onServiceLost(info: NsdServiceInfo) = Unit
            }

        return try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discovery)
            found.await(timeoutMs, TimeUnit.MILLISECONDS)
            port.get().takeIf { it > 0 }
        } catch (t: Throwable) {
            Log.w(TAG, "discovery failed for $serviceType", t)

            null
        } finally {
            runCatching { nsd.stopServiceDiscovery(discovery) }
        }
    }

    /** True when the record points at an address this device owns. */
    private fun isLocal(info: NsdServiceInfo): Boolean {
        val host = info.host?.hostAddress ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && info.hostAddresses.any { it.hostAddress == host }) {
            return true
        }

        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().any { nic ->
                nic.inetAddresses.toList().any { it.hostAddress == host }
            }
        }.getOrDefault(false)
    }

    /** True when something already listens on 127.0.0.1:[port] — the local adbd. */
    private fun isListening(port: Int): Boolean =
        try {
            ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", port), 1)

                false
            }
        } catch (_: IOException) {
            true
        }
}
