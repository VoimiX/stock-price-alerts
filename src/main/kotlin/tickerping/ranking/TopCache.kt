package tickerping.ranking

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Ticker

internal val topCache = TopCache()

internal data class TopCacheStats(val hits: Long, val misses: Long)

internal class TopCache(ticker: Ticker = Ticker.systemTicker()) {
    private val caches = TopPeriod.entries.associateWith { period ->
        Caffeine.newBuilder()
            .ticker(ticker)
            .recordStats()
            .expireAfterWrite(period.ttl)
            .build<TopPeriod, List<String>>()
    }

    fun get(period: TopPeriod, load: (TopPeriod) -> List<String>): List<String> =
        caches.getValue(period).get(period) { load(it) }

    fun stats(): Map<String, TopCacheStats> = caches.entries.associate { (period, cache) ->
        val stats = cache.stats()
        period.command to TopCacheStats(stats.hitCount(), stats.missCount())
    }

    fun invalidate() = caches.forEach { (period, cache) -> cache.invalidate(period) }
}
