package tickerping.health

import com.sun.net.httpserver.Filter
import com.sun.net.httpserver.HttpExchange
import java.sql.Connection
import java.time.Instant
import tickerping.persistence.activeConnections
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.ranking.topCache
import tickerping.scheduler.loop

internal object ApiTiming : Filter() {
    private val bins = mutableMapOf<Int, Long>()
    override fun description() = "API response time"

    override fun doFilter(exchange: HttpExchange, chain: Chain) {
        val start = System.nanoTime()
        try {
            chain.doFilter(exchange)
        } finally {
            if (exchange.requestURI.path in setOf("/internal/telegram", "/admin/api/stats") &&
                exchange.responseCode !in setOf(401, 403)) {
                val ms = ((System.nanoTime() - start + 999999) / 1000000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
                synchronized(bins) { bins.merge(ms, 1L, Long::plus) }
            }
        }
    }

    fun snapshot() = synchronized(bins) { bins.toMap() }

    fun acknowledge(saved: Map<Int, Long>) = synchronized(bins) {
        saved.forEach { (ms, count) -> bins.compute(ms) { _, n -> (n!! - count).takeIf { it > 0 } } }
    }
}

internal data class ResourceAverage(val value: Double?, val samples: Int)
internal data class ResourceAverages(
    val measuredAt: Long,
    val processCpu: ResourceAverage,
    val environmentCpu: ResourceAverage,
    val ram: ResourceAverage
)

@Volatile
private var lastAverages: ResourceAverages? = null

internal fun recentAverages(now: Long) = lastAverages?.takeIf { now - it.measuredAt in 0..120 }

internal fun Connection.resourceAverages(now: Long): ResourceAverages =
    rows("""select avg(app), count(app), avg(host), count(host), avg(memory), count(memory)
        from (
            select avg(process_cpu) app, avg(cpu) host, avg(ram) memory
            from metric_samples where ts > ? and ts <= ?
            group by ts / 60
        ) minutes""", now - 7200, now) { row ->
        fun metric(i: Int) = ResourceAverage((row.getObject(i) as? Number)?.toDouble(), row.getInt(i + 1))
        ResourceAverages(now, metric(1), metric(3), metric(5))
    }.single()

internal fun startMetricHistory() {
    var previous = 0L
    var hits = 0L
    var misses = 0L
    var peak = 0
    loop("metric-history", 5000L) {
        peak = maxOf(peak, activeConnections())
        val now = Instant.now().epochSecond
        if (now / 60 == previous / 60) return@loop
        val stats = topCache.stats().values
        val h = stats.sumOf { it.hits }
        val m = stats.sumOf { it.misses }
        val bins = ApiTiming.snapshot()
        saveMetrics(now, peak, h - hits, m - misses, bins)
        ApiTiming.acknowledge(bins)
        previous = now
        hits = h
        misses = m
        peak = 0
    }
}

internal fun saveMetrics(now: Long, peak: Int, hits: Long, misses: Long, bins: Map<Int, Long>) {
    val r = resources()
    lastAverages = transaction {
        createStatement().use { it.execute("set local statement_timeout = '3s'") }
        change("""insert into metric_samples(ts,process_cpu,cpu,ram,swap,db_bytes,active,hits,misses)
            values (?,nullif(?::real,-1),nullif(?::real,-1),nullif(?::bigint,-1),nullif(?::bigint,-1),pg_database_size(current_database()),?,?,?)
            on conflict(ts) do update set active=greatest(metric_samples.active,excluded.active),
            hits=metric_samples.hits+excluded.hits, misses=metric_samples.misses+excluded.misses""",
            now, r["processCpuPercent"] ?: -1, r["environmentCpuPercent"] ?: -1, r["ramUsedBytes"] ?: -1,
            r["swapUsedBytes"] ?: -1, peak, hits, misses)
        if (bins.isNotEmpty()) prepareStatement("""insert into api_latency values (?,?,?)
            on conflict(ts,ms) do update set requests=api_latency.requests+excluded.requests""").use { ps ->
            for ((ms, count) in bins) {
                ps.setLong(1, now)
                ps.setInt(2, ms)
                ps.setLong(3, count)
                ps.addBatch()
            }
            ps.executeBatch()
        }
        change("delete from metric_samples where ts < ?", now - 30 * 86400)
        resourceAverages(now)
    }
}

internal fun metricHistory(period: String, now: Long = Instant.now().epochSecond): Map<String, Any?>? {
    val (span, step) = when (period) {
        "1h" -> 3600 to 60
        "6h" -> 21600 to 300
        "24h" -> 86400 to 900
        "7d" -> 604800 to 7200
        "30d" -> 2592000 to 21600
        else -> return null
    }
    val start = now - span
    return transaction {
        isReadOnly = true
        createStatement().use { it.execute("set local statement_timeout = '3s'") }
        val histogram = rows("""select ts/? as slot,ms,sum(requests) from api_latency
            where ts between ? and ? group by 1,2 order by 1,2""", step, start, now) {
            Triple(it.getLong(1), it.getInt(2), it.getLong(3))
        }.groupBy { it.first }
        val points = rows("""select ts/? as slot,avg(cpu),avg(ram),avg(swap),max(active),
            100.0*sum(hits)/nullif(sum(hits+misses),0),avg(db_bytes),avg(ts)
            from metric_samples where ts between ? and ? group by 1 order by 1""", step, start, now) { row ->
            val slot = row.getLong(1)
            val bins = histogram[slot].orEmpty()
            val total = bins.sumOf { it.third }
            fun percentile(p: Int): Int? {
                var count = 0L
                return bins.firstOrNull {
                    count += it.third
                    count * 100 >= total * p
                }?.second
            }
            mapOf("ts" to slot * step, "sample" to row.getLong(8), "cpu" to row.getObject(2),
                "ram" to row.getObject(3), "swap" to row.getObject(4), "active" to row.getInt(5),
                "cache" to row.getObject(6), "db" to row.getLong(7), "requests" to total,
                "p50" to percentile(50), "p95" to percentile(95), "max" to bins.maxOfOrNull { it.second })
        }
        // Compare raw minute samples independently of chart resolution. Avoid stale baselines after outages.
        val delta = rows("""select latest.db_bytes - (
                select db_bytes from metric_samples
                where ts between latest.ts - 86520 and latest.ts - 86400 order by ts desc limit 1
            ) from metric_samples latest where latest.ts between ? and ? order by latest.ts desc limit 1""",
            now - 120, now) { it.getObject(1) as Long? }.firstOrNull()
        mapOf("start" to start, "end" to now, "step" to step, "points" to points, "dbChange24h" to delta)
    }
}
