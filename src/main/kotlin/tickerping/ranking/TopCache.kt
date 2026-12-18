package tickerping.ranking

import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import tickerping.logging.log
import tickerping.persistence.transaction
import tickerping.scheduler.jobs
import tickerping.scheduler.loop

private val rankingExecutor = Executors.newSingleThreadExecutor { task ->
    Thread(task, "ranking-loader").apply { isDaemon = true }
}
internal val topCache = TopCache(rankingExecutor) { period, now ->
    transaction {
        isReadOnly = true
        createStatement().use { it.execute("set local statement_timeout = '10s'") }
        topMovers(period, now)
    }
}

internal data class TopCacheStats(val hits: Long, val misses: Long)

private val moscowTime = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.of("Europe/Moscow"))

internal class TopCache(
    private val executor: Executor,
    private val clock: Clock = Clock.systemUTC(),
    private val load: (TopPeriod, Instant) -> List<String>
) {
    private data class Snapshot(val at: Instant, val messages: List<String>)

    private val caches = TopPeriod.entries.associateWith {
        Caffeine.newBuilder().recordStats().build<TopPeriod, Snapshot>()
    }
    private val pending = mutableMapOf<TopPeriod, CountDownLatch>()
    private val retryAt = mutableMapOf<TopPeriod, Instant>()
    private var generation = 0L

    private fun sameWindow(period: TopPeriod, at: Instant, now: Instant) =
        period != TopPeriod.SESSION || mainSession(at) == mainSession(now)

    fun get(period: TopPeriod): List<String> {
        val cache = caches.getValue(period)
        var snapshot = cache.getIfPresent(period)
        if (snapshot == null || !sameWindow(period, snapshot.at, clock.instant())) {
            request(period)?.await(1, TimeUnit.SECONDS)
            snapshot = cache.asMap()[period]?.takeIf { sameWindow(period, it.at, clock.instant()) }
                ?: return listOf("Рейтинг за ${period.label} пока не готов. Повторите ${period.command} чуть позже.")
        }
        if (clock.instant() < snapshot.at.plus(period.ttl)) return snapshot.messages
        request(period)
        val note = "Последний расчёт — ${moscowTime.format(snapshot.at)} МСК. Данные обновляются."
        return snapshot.messages.map { "$it\n\n$note" }
    }

    // Both the scheduler and Telegram share one pending calculation per period.
    @Synchronized
    private fun request(period: TopPeriod): CountDownLatch? {
        pending[period]?.let { return it }
        val cache = caches.getValue(period)
        val now = clock.instant()
        if (retryAt[period]?.isAfter(now) == true) return null
        val cachedAt = cache.asMap()[period]?.at
        if (cachedAt != null && sameWindow(period, cachedAt, now) && cachedAt.plus(period.ttl).isAfter(now)) return null
        val version = generation
        val done = CountDownLatch(1)
        pending[period] = done
        executor.execute {
            try {
                val at = clock.instant()
                val messages = load(period, at).ifEmpty {
                    listOf("За ${period.label} нет данных о движениях от 1%.")
                }
                synchronized(this) {
                    if (generation == version) {
                        cache.put(period, Snapshot(at, messages))
                        retryAt.remove(period)
                    }
                }
            } catch (e: Exception) {
                synchronized(this) {
                    if (generation == version) retryAt[period] = clock.instant().plusSeconds(30)
                }
                log.warn("Ошибка обновления ${period.command}", e)
            } finally {
                synchronized(this) { pending.remove(period) }
                done.countDown()
            }
        }
        return done
    }

    fun refreshDue() {
        for (period in TopPeriod.entries) {
            if (jobs.stopping) throw InterruptedException()
            request(period)?.await()
        }
        synchronized(this) { check(retryAt.isEmpty()) { "Ranking refresh failed" } }
    }

    fun stats(): Map<String, TopCacheStats> = caches.entries.associate { (period, cache) ->
        val stats = cache.stats()
        period.command to TopCacheStats(stats.hitCount(), stats.missCount())
    }

    @Synchronized
    fun invalidate() {
        generation++
        retryAt.clear()
        caches.values.forEach { it.invalidateAll() }
    }
}

internal fun startRankingRefresh() {
    loop("rankings", 5000, timeoutSeconds = 150, retryDelay = 30000, action = topCache::refreshDue)
}

internal fun stopRankingRefresh() {
    rankingExecutor.shutdownNow()
}
