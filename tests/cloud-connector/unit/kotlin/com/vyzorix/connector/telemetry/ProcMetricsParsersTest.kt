@file:Suppress("ktlint:standard:max-line-length")

package com.vyzorix.connector.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcMetricsParsersTest {
    @Test
    fun `parses the aggregate cpu line and sums idle plus iowait`() {
        val text =
            """
            cpu  100 20 30 400 50 0 0 0 0 0
            cpu0 50 10 15 200 25 0 0 0 0 0
            """.trimIndent()

        val times = parseProcStat(text)

        assertEquals(600L, times?.totalJiffies)
        assertEquals(450L, times?.idleJiffies)
    }

    @Test
    fun `returns null when there is no cpu line`() {
        assertNull(parseProcStat("intr 123\nctxt 456\n"))
    }

    @Test
    fun `parses meminfo values in kilobytes`() {
        val text =
            """
            MemTotal:        8000000 kB
            MemFree:          500000 kB
            MemAvailable:    3000000 kB
            Buffers:           10000 kB
            Cached:           900000 kB
            SwapTotal:        200000 kB
            SwapFree:         150000 kB
            """.trimIndent()

        val info = parseMemInfo(text)

        assertEquals(8_000_000L, info.totalKb)
        assertEquals(3_000_000L, info.availableKb)
        assertEquals(500_000L, info.freeKb)
        assertEquals(10_000L, info.buffersKb)
        assertEquals(900_000L, info.cachedKb)
        assertEquals(200_000L, info.swapTotalKb)
        assertEquals(150_000L, info.swapFreeKb)
    }

    @Test
    fun `parses proc net dev and aggregates non-loopback interfaces`() {
        val text =
            """
            Inter-|   Receive                                                |  Transmit
             face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                lo: 1000 10 0 0 0 0 0 0 1000 10 0 0 0 0 0 0
              wlan0: 5000 50 2 3 0 0 0 0 7000 70 4 5 0 0 0 0
             rmnet0: 3000 30 6 7 0 0 0 0 2000 20 8 9 0 0 0 0
            """.trimIndent()

        val stats = parseProcNetDev(text)

        assertEquals(5000L, stats["wlan0"]?.rxBytes)
        assertEquals(7000L, stats["wlan0"]?.txBytes)
        assertEquals(2L, stats["wlan0"]?.rxErrors)
        assertEquals(3L, stats["wlan0"]?.rxDropped)

        val aggregate = aggregateContainerNetwork(stats)
        assertEquals(8000L, aggregate.rxBytes)
        assertEquals(9000L, aggregate.txBytes)
        assertEquals(8L, aggregate.rxErrors)
        assertEquals(12L, aggregate.txErrors)
        assertEquals(10L, aggregate.rxDropped)
        assertEquals(14L, aggregate.txDropped)
    }

    @Test
    fun `parses per-core cpu lines in order`() {
        val text =
            """
            cpu  300 60 90 1200 150 0 0 0 0 0
            cpu0 100 20 30 400 50 0 0 0 0 0
            cpu1 200 40 60 800 100 0 0 0 0 0
            """.trimIndent()

        val cores = parseProcStatPerCore(text)

        assertEquals(2, cores.size)
        assertEquals(600L, cores[0].totalJiffies)
        assertEquals(450L, cores[0].idleJiffies)
        assertEquals(1200L, cores[1].totalJiffies)
        assertEquals(900L, cores[1].idleJiffies)
    }

    @Test
    fun `parses extended meminfo fields`() {
        val text =
            """
            MemTotal:        8000000 kB
            MemAvailable:    3000000 kB
            Cached:           900000 kB
            Buffers:           10000 kB
            Slab:             120000 kB
            Dirty:              2048 kB
            Writeback:           512 kB
            """.trimIndent()

        val info = parseMemInfo(text)

        assertEquals(900_000L, info.cachedKb)
        assertEquals(10_000L, info.buffersKb)
        assertEquals(120_000L, info.slabKb)
        assertEquals(2_048L, info.dirtyKb)
        assertEquals(512L, info.writebackKb)
    }

    @Test
    fun `parses self status threads and rss`() {
        val text =
            """
            Name:com.vyzorix.connector
            VmSize:  4000000 kB
            VmRSS:    120000 kB
            Threads: 42
            """.trimIndent()

        val status = parseProcSelfStatus(text)

        assertEquals(42, status.threads)
        assertEquals(120_000L, status.vmRssKb)
        assertEquals(4_000_000L, status.vmSizeKb)
    }

    @Test
    fun `parses self io byte counters`() {
        val text =
            """
            rchar: 12345
            wchar: 67890
            read_bytes: 4096
            write_bytes: 8192
            """.trimIndent()

        val io = parseProcSelfIo(text)

        assertEquals(4_096L, io.readBytes)
        assertEquals(8_192L, io.writeBytes)
    }

    @Test
    fun `lists non-loopback interfaces sorted`() {
        val text =
            """
            lo: 1000 10 0 0 0 0 0 0 1000 10 0 0 0 0 0 0
            wlan0: 5000 50 2 3 0 0 0 0 7000 70 4 5 0 0 0 0
            rmnet0: 3000 30 6 7 0 0 0 0 2000 20 8 9 0 0 0 0
            """.trimIndent()

        val names = nonLoopbackInterfaces(parseProcNetDev(text)).map { it.first }

        assertEquals(listOf("rmnet0", "wlan0"), names)
    }
}
