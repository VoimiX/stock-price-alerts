package tickerping

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import tickerping.ranking.TopCache
import tickerping.ranking.TopCacheStats
import tickerping.ranking.TopPeriod

class TopCacheTest {
    @Test
    fun countsHitsAndMissesPerCommandSinceStartup() {
        var seconds = 0L
        val cache = TopCache { TimeUnit.SECONDS.toNanos(seconds) }
        fun read(period: TopPeriod) = cache.get(period) { listOf(it.command) }
        assertEquals(TopCacheStats(0, 0), cache.stats()["/top"])
        read(TopPeriod.DAY)
        read(TopPeriod.WEEK)
        seconds = 120
        read(TopPeriod.DAY)
        read(TopPeriod.WEEK)
        cache.invalidate()
        val expected = mapOf(
            "/top" to TopCacheStats(0, 2),
            "/top_week" to TopCacheStats(1, 1),
            "/top_month" to TopCacheStats(0, 0)
        )
        assertEquals(expected, cache.stats())
        assertEquals(expected, cache.stats())
    }

    @Test
    fun expiresFromWriteAndKeepsPeriodsSeparate() {
        var seconds = 0L
        val cache = TopCache { TimeUnit.SECONDS.toNanos(seconds) }
        fun read(period: TopPeriod) = cache.get(period) { listOf("$it@$seconds") }.single()
        TopPeriod.entries.forEach { assertEquals("$it@0", read(it)) }
        for ((period, expiry) in listOf(TopPeriod.DAY to 120L, TopPeriod.WEEK to 3600L, TopPeriod.MONTH to 7200L)) {
            seconds = expiry - 1
            assertEquals("$period@0", read(period))
            seconds = expiry
            assertEquals("$period@$seconds", read(period))
        }
        cache.invalidate()
        seconds++
        TopPeriod.entries.forEach { assertEquals("$it@$seconds", read(it)) }
    }

    @Test
    fun concurrentMissesLoadOnce() {
        val cache = TopCache()
        val calls = AtomicInteger()
        val start = CyclicBarrier(16)
        Executors.newFixedThreadPool(16).use { pool ->
            val results = List(16) {
                pool.submit<String> {
                    start.await(5, TimeUnit.SECONDS)
                    cache.get(TopPeriod.DAY) { listOf(calls.incrementAndGet().toString()) }.single()
                }
            }
            results.forEach { assertEquals("1", it.get(10, TimeUnit.SECONDS)) }
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun retriesAfterFailure() {
        val cache = TopCache()
        assertFailsWith<IllegalStateException> { cache.get(TopPeriod.DAY) { error("Unavailable") } }
        assertEquals("OK", cache.get(TopPeriod.DAY) { listOf("OK") }.single())
    }
}
