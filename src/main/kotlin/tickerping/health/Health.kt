package tickerping.health

import com.sun.management.OperatingSystemMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.round
import tickerping.logging.log
import tickerping.market.Market
import tickerping.market.moex.MoexQuoteLoader
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.ranking.topCache

internal enum class HealthState { UP, STARTING, DEGRADED, DOWN }

internal data class WorkerPulse(
    val started: Long,
    val timeout: Long,
    val lastSuccess: Long? = null,
    val consecutiveErrors: Int = 0
) {
    fun state(now: Long) = when {
        now - (lastSuccess ?: started) > timeout -> HealthState.DOWN
        consecutiveErrors > 0 -> HealthState.DEGRADED
        lastSuccess == null -> HealthState.STARTING
        else -> HealthState.UP
    }
}

internal val workers = ConcurrentHashMap<String, WorkerPulse>()

internal fun resources(): Map<String, Any?> {
    val os = ManagementFactory.getOperatingSystemMXBean() as? OperatingSystemMXBean
    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
    val visibleMemory = os?.totalMemorySize?.takeIf { it > 0 }
    val resident = runCatching {
        Files.newBufferedReader(Path.of("/proc/self/status")).useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }
                ?.substringAfter(':')?.substringBefore("kB")?.trim()?.toLongOrNull()?.times(1024)
        }
    }.getOrNull()
    return mapOf(
        "availableProcessors" to Runtime.getRuntime().availableProcessors(),
        "processCpuPercent" to os?.processCpuLoad?.takeIf { it >= 0 }?.let { round(it * 1000) / 10 },
        "environmentCpuPercent" to os?.cpuLoad?.takeIf { it >= 0 }?.let { round(it * 1000) / 10 },
        "environmentMemoryBytes" to visibleMemory,
        "environmentFreeBytes" to os?.freeMemorySize?.takeIf { it >= 0 },
        "processResidentBytes" to resident,
        "heapUsedBytes" to heap.used,
        "heapMaxBytes" to heap.max.takeIf { it > 0 },
        "threads" to ManagementFactory.getThreadMXBean().threadCount
    ) + LinuxMetrics.snapshot()
}

internal fun healthReport(): Map<String, Any?> {
    val now = Instant.now()
    val states = mutableListOf(HealthState.UP)
    val report = linkedMapOf<String, Any?>(
        "time" to now.toString(),
        "uptimeSeconds" to ManagementFactory.getRuntimeMXBean().uptime / 1000,
        "resources" to resources(),
        "resourceAverages2h" to recentAverages(now.epochSecond),
        "topCache" to topCache.stats(),
        "monitoringEnabled" to workers.keys.any { it.startsWith("prices-") }
    )
    val probe = MoexQuoteLoader.circuit.nextProbe
    if (probe != null) {
        states.add(HealthState.DOWN)
        report["moexNextProbeAt"] = probe.toString()
    }
    val snapshot = workers.toSortedMap()
    report["workers"] = snapshot.mapValues { (name, pulse) ->
        val state = if (name == "prices-${Market.MOEX}" && probe != null) HealthState.DOWN else pulse.state(now.epochSecond)
        // A slow optional snapshot must not mark the entire service DOWN.
        states.add(if ((name == "database-metrics" || name == "rankings") && state == HealthState.DOWN) HealthState.DEGRADED else state)
        mapOf("status" to state, "lastSuccessAt" to pulse.lastSuccess?.let { Instant.ofEpochSecond(it).toString() },
            "consecutiveErrors" to pulse.consecutiveErrors, "timeoutSeconds" to pulse.timeout)
    }
    val start = System.nanoTime()
    try {
        transaction {
            val db = this
            db.isReadOnly = true
            db.createStatement().use { it.execute("set local statement_timeout = '2s'") }
            val queue = db.rows("""select count(*) filter (where d.message_id is null or d.next_attempt_at is not null),
                count(*) filter (where d.last_error is not null and d.next_attempt_at is not null),
                count(*) filter (where d.message_id is not null and d.next_attempt_at is null)
                from messages m left join message_delivery d on d.message_id=m.id""") {
                mapOf("pending" to it.getLong(1), "retrying" to it.getLong(2), "rejected" to it.getLong(3))
            }.single()
            report["failedUpdates"] = db.rows("select count(*) from failed_updates") { it.getLong(1) }.single()
            report["queue"] = queue
            if (queue.getValue("retrying") > 0 || queue.getValue("rejected") > 0) states.add(HealthState.DEGRADED)
            report["markets"] = db.rows("select market,finished,total,updated,failed,last_data from quote_polls") {
                val market = it.getString(1)
                val pulse = snapshot["prices-$market"]
                if (pulse?.lastSuccess == null) return@rows null
                val total = it.getInt(3)
                val failed = it.getInt(5)
                val state = when {
                    market == Market.MOEX.name && probe != null -> HealthState.DOWN
                    total > 0 && failed >= total -> HealthState.DOWN
                    failed > 0 || total == 0 -> HealthState.DEGRADED
                    else -> HealthState.UP
                }
                states.add(state)
                market to mapOf("status" to maxOf(state, pulse.state(now.epochSecond)),
                    "lastPollAt" to Instant.ofEpochSecond(it.getLong(2)).toString(),
                    "tracked" to total, "updated" to it.getInt(4), "failed" to failed,
                    "lastDataPollAt" to it.getTimestampFromEpoch(6))
            }.filterNotNull().toMap()
        }
        val checkMs = (System.nanoTime() - start) / 1_000_000
        report["database"] = mapOf("status" to HealthState.UP, "checkMs" to checkMs, "storage" to storageMetrics.snapshot)
    } catch (e: SQLException) {
        log.error("Ошибка проверки PostgreSQL", e)
        states.add(HealthState.DOWN)
        report["database"] = mapOf("status" to HealthState.DOWN)
    }
    report["status"] = states.max()
    return report
}

private fun java.sql.ResultSet.getTimestampFromEpoch(column: Int): String? =
    getObject(column, java.lang.Long::class.java)?.let { Instant.ofEpochSecond(it.toLong()).toString() }
