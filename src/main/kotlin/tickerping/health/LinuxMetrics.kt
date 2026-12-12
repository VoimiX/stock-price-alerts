package tickerping.health

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.round
import kotlin.math.roundToLong
import tickerping.scheduler.jobs

internal data class LinuxSample(
    val nanos: Long,
    val memory: Map<String, Long>,
    val pages: Map<String, Long>,
    val cpu: List<Long>
) {
    fun metrics(previous: LinuxSample?, pageSize: Long?): Map<String, Number?> {
        fun bytes(key: String) = memory[key]?.times(1024L)
        fun used(total: String, available: String): Long? {
            val capacity = bytes(total) ?: return null
            val free = bytes(available) ?: return null
            return (capacity - free).takeIf { it in 0..capacity }
        }
        val elapsed = previous?.let { nanos - it.nanos }?.takeIf { it > 0 }
        fun rate(key: String): Long? {
            if (previous == null || elapsed == null || pageSize == null) return null
            val delta = (pages[key] ?: return null) - (previous.pages[key] ?: return null)
            return if (delta < 0) null else (delta.toDouble() * pageSize * 1e9 / elapsed).roundToLong()
        }
        // Guest counters are already included in user and nice time.
        val wait = if (previous != null && elapsed != null && cpu.size == 8 && previous.cpu.size == 8) {
            val total = cpu.sum() - previous.cpu.sum()
            val waiting = cpu[4] - previous.cpu[4]
            if (total > 0 && waiting in 0..total) round(waiting * 1000.0 / total) / 10 else null
        } else null
        return mapOf(
            "ramTotalBytes" to bytes("MemTotal"),
            "ramUsedBytes" to used("MemTotal", "MemAvailable"),
            "swapTotalBytes" to bytes("SwapTotal"),
            "swapUsedBytes" to used("SwapTotal", "SwapFree"),
            "swapInBytesPerSecond" to rate("pswpin"),
            "swapOutBytesPerSecond" to rate("pswpout"),
            "ioWaitPercent" to wait
        )
    }
}

private val spaces = Regex("\\s+")

private fun counters(path: String, keys: Set<String>): Map<String, Long> = runCatching {
    Files.newBufferedReader(Path.of(path)).useLines { lines ->
        lines.mapNotNull { line ->
            val key = line.substringBefore(' ').removeSuffix(":")
            if (key !in keys) return@mapNotNull null
            key to (line.split(spaces).getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null)
        }.take(keys.size).toMap()
    }
}.getOrDefault(emptyMap())

internal object LinuxMetrics {
    @Volatile
    private var values = LinuxSample(0, emptyMap(), emptyMap(), emptyList()).metrics(null, null)

    fun snapshot() = values

    fun start() {
        if (!Files.isDirectory(Path.of("/proc"))) return
        jobs.launch("linux-metrics") {
            val pageSize = counters("/proc/self/smaps", setOf("KernelPageSize"))["KernelPageSize"]?.times(1024L)
            var previous: LinuxSample? = null
            while (true) {
                val memory = counters("/proc/meminfo", setOf("MemTotal", "MemAvailable", "SwapTotal", "SwapFree"))
                val pages = counters("/proc/vmstat", setOf("pswpin", "pswpout"))
                val cpu = runCatching {
                    Files.newBufferedReader(Path.of("/proc/stat")).use {
                        it.readLine().split(spaces).drop(1).take(8).map(String::toLong)
                    }
                }.getOrDefault(emptyList())
                val sample = LinuxSample(System.nanoTime(), memory, pages, cpu)
                values = sample.metrics(previous, pageSize)
                previous = sample
                if (jobs.waitForStop(5000)) break
            }
        }
    }
}
