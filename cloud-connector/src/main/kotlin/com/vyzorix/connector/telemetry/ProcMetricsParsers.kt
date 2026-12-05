package com.vyzorix.connector.telemetry

/*
 * Pure parsers for the kernel files the telemetry collector reads. Kept free of
 * Android types so they can be unit-tested on the JVM with fixtures.
 */

// `/proc/stat` fields: user nice system idle iowait; the rest are newer.
private const val STAT_MIN_FIELDS = 5
private const val STAT_IDLE_INDEX = 3
private const val STAT_IOWAIT_INDEX = 4

// `/proc/net/dev` transmit counters, per the kernel's column order.
private const val NETDEV_TX_ERRORS_INDEX = 10
private const val NETDEV_TX_DROPPED_INDEX = 11

data class CpuTimes(
    val totalJiffies: Long,
    val idleJiffies: Long,
)

data class MemInfo(
    val totalKb: Long,
    val availableKb: Long,
    val freeKb: Long,
    val buffersKb: Long,
    val cachedKb: Long,
    val swapTotalKb: Long,
    val swapFreeKb: Long,
    val slabKb: Long = 0,
    val dirtyKb: Long = 0,
    val writebackKb: Long = 0,
)

data class NetDevStats(
    val rxBytes: Long,
    val txBytes: Long,
    val rxErrors: Long,
    val txErrors: Long,
    val rxDropped: Long,
    val txDropped: Long,
)

data class SelfStatus(
    val threads: Int,
    val vmRssKb: Long,
    val vmSizeKb: Long,
)

data class SelfIo(
    val readBytes: Long,
    val writeBytes: Long,
)

/** Parses the aggregate `cpu` line of `/proc/stat`. */
fun parseProcStat(text: String): CpuTimes? {
    val line = text.lineSequence().firstOrNull { it.startsWith("cpu ") } ?: return null
    return cpuTimesOf(line)
}

/** Parses every per-core `cpuN` line of `/proc/stat`, in core order. */
fun parseProcStatPerCore(text: String): List<CpuTimes> =
    text
        .lineSequence()
        .filter { it.startsWith("cpu") && !it.startsWith("cpu ") }
        .mapNotNull { cpuTimesOf(it) }
        .toList()

private fun cpuTimesOf(line: String): CpuTimes? {
    val fields = line.trim().split(Regex("\\s+"))
    if (fields.size < STAT_MIN_FIELDS) return null
    val values = fields.drop(1).mapNotNull { it.toLongOrNull() }
    if (values.isEmpty()) return null
    val idle =
        (values.getOrNull(STAT_IDLE_INDEX) ?: 0L) + (values.getOrNull(STAT_IOWAIT_INDEX) ?: 0L)
    return CpuTimes(totalJiffies = values.sum(), idleJiffies = idle)
}

/** Parses `/proc/meminfo`; values are kB. Missing keys are 0. */
fun parseMemInfo(text: String): MemInfo {
    val values = HashMap<String, Long>()
    for (line in text.lineSequence()) {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2) continue
        val key = parts[0].removeSuffix(":")
        val value = parts[1].toLongOrNull() ?: continue
        values[key] = value
    }
    return MemInfo(
        totalKb = values["MemTotal"] ?: 0L,
        availableKb = values["MemAvailable"] ?: 0L,
        freeKb = values["MemFree"] ?: 0L,
        buffersKb = values["Buffers"] ?: 0L,
        cachedKb = values["Cached"] ?: 0L,
        swapTotalKb = values["SwapTotal"] ?: 0L,
        swapFreeKb = values["SwapFree"] ?: 0L,
        slabKb = values["Slab"] ?: 0L,
        dirtyKb = values["Dirty"] ?: 0L,
        writebackKb = values["Writeback"] ?: 0L,
    )
}

/** Parses the memory and thread lines of `/proc/self/status`. */
fun parseProcSelfStatus(text: String): SelfStatus {
    var threads = 0
    var rssKb = 0L
    var sizeKb = 0L
    for (line in text.lineSequence()) {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2) continue
        when (parts[0]) {
            "Threads:" -> threads = parts[1].toIntOrNull() ?: 0
            "VmRSS:" -> rssKb = parts[1].toLongOrNull() ?: 0L
            "VmSize:" -> sizeKb = parts[1].toLongOrNull() ?: 0L
        }
    }
    return SelfStatus(threads = threads, vmRssKb = rssKb, vmSizeKb = sizeKb)
}

/** Parses the byte counters of `/proc/self/io`. */
fun parseProcSelfIo(text: String): SelfIo {
    var read = 0L
    var write = 0L
    for (line in text.lineSequence()) {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2) continue
        when (parts[0]) {
            "read_bytes:" -> read = parts[1].toLongOrNull() ?: 0L
            "write_bytes:" -> write = parts[1].toLongOrNull() ?: 0L
        }
    }
    return SelfIo(readBytes = read, writeBytes = write)
}

/**
 * Parses `/proc/net/dev`. The format has two header lines; each data line is
 * `iface: rx_bytes rx_packets rx_errs rx_drop ... tx_bytes tx_packets tx_errs tx_drop ...`.
 */
fun parseProcNetDev(text: String): Map<String, NetDevStats> {
    val result = HashMap<String, NetDevStats>()
    for (line in text.lineSequence()) {
        val colon = line.indexOf(':')
        if (colon <= 0) continue
        val name = line.substring(0, colon).trim()
        if (name.isEmpty()) continue
        val fields = line.substring(colon + 1).trim().split(Regex("\\s+"))
        if (fields.size < 16) continue

        fun at(index: Int): Long = fields.getOrNull(index)?.toLongOrNull() ?: 0L
        result[name] =
            NetDevStats(
                rxBytes = at(0),
                rxErrors = at(2),
                rxDropped = at(3),
                txBytes = at(8),
                txErrors = at(NETDEV_TX_ERRORS_INDEX),
                txDropped = at(NETDEV_TX_DROPPED_INDEX),
            )
    }
    return result
}

/** Every interface except loopback, sorted by name, for a per-interface breakdown. */
fun nonLoopbackInterfaces(stats: Map<String, NetDevStats>): List<Pair<String, NetDevStats>> =
    stats
        .filterKeys { it != "lo" }
        .toSortedMap()
        .map { (name, value) -> name to value }

/** Sums every non-loopback interface. */
fun aggregateContainerNetwork(stats: Map<String, NetDevStats>): NetDevStats {
    var rxBytes = 0L
    var txBytes = 0L
    var rxErrors = 0L
    var txErrors = 0L
    var rxDropped = 0L
    var txDropped = 0L
    for ((name, value) in stats) {
        if (name == "lo") continue
        rxBytes += value.rxBytes
        txBytes += value.txBytes
        rxErrors += value.rxErrors
        txErrors += value.txErrors
        rxDropped += value.rxDropped
        txDropped += value.txDropped
    }
    return NetDevStats(rxBytes, txBytes, rxErrors, txErrors, rxDropped, txDropped)
}
