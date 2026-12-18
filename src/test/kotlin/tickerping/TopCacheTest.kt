package tickerping

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import tickerping.ranking.TopCache
import tickerping.ranking.TopCacheStats
import tickerping.ranking.TopPeriod

class TopCacheTest {
    private var now = Instant.parse("2026-12-14T23:15:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = Clock.fixed(now, zone)
    }
    private val direct = Executor { it.run() }

    @Test
    fun sessionChangesImmediatelyAtOpenAndClose() {
        val cache = TopCache(direct, clock) { _, at -> listOf(at.toString()) }
        for (time in listOf("06:00", "16:00")) {
            val boundary = Instant.parse("2026-12-18T" + time + ":00Z")
            now = boundary.minusSeconds(1)
            cache.refreshDue()
            now = boundary
            assertEquals(listOf(now.toString()), cache.get(TopPeriod.SESSION))
        }
    }

    @Test
    fun coldLoadAndBackgroundRefreshKeepUserStatsSeparate() {
        val cache = TopCache(direct, clock) { _, _ -> emptyList() }
        assertContains(cache.get(TopPeriod.WEEK).single(), "нет данных")
        cache.refreshDue()
        cache.get(TopPeriod.WEEK)
        cache.invalidate()
        assertEquals(TopCacheStats(1, 1), cache.stats()["/top_week"])
        assertEquals(TopCacheStats(0, 0), cache.stats()["/top"])
    }

    @Test
    fun refreshesOnlyDuePeriodsWithoutAnyUserRequests() {
        val start = now
        val updated = mutableSetOf<TopPeriod>()
        val cache = TopCache(direct, clock) { period, _ ->
            updated.add(period)
            listOf(period.command)
        }
        fun checkAt(seconds: Long, vararg periods: TopPeriod) {
            now = start.plusSeconds(seconds)
            updated.clear()
            cache.refreshDue()
            assertEquals(periods.toSet(), updated)
        }
        checkAt(0, TopPeriod.DAY, TopPeriod.SESSION, TopPeriod.WEEK, TopPeriod.MONTH)
        checkAt(119)
        checkAt(120, TopPeriod.DAY, TopPeriod.SESSION)
        checkAt(3600, TopPeriod.DAY, TopPeriod.SESSION, TopPeriod.WEEK)
        checkAt(7200, TopPeriod.DAY, TopPeriod.SESSION, TopPeriod.WEEK, TopPeriod.MONTH)
    }

    @Test
    fun concurrentMissesShareOneCalculation() {
        val calls = AtomicInteger()
        Executors.newFixedThreadPool(16).use { pool ->
            Executors.newSingleThreadExecutor().use { loader ->
                val cache = TopCache(loader, clock) { _, _ -> listOf(calls.incrementAndGet().toString()) }
                val start = java.util.concurrent.CyclicBarrier(16)
                val replies = List(16) {
                    pool.submit<String> {
                        start.await(5, TimeUnit.SECONDS)
                        cache.get(TopPeriod.DAY).single()
                    }
                }
                replies.forEach { assertEquals("1", it.get(6, TimeUnit.SECONDS)) }
                assertEquals(1, calls.get())
            }
        }
    }

    @Test
    fun slowColdLoadContinuesAfterCallerStopsWaiting() {
        val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val cache = TopCache(Executor { queue.add(it) }, clock) { _, _ -> listOf("loaded") }
        Executors.newSingleThreadExecutor().use { pool ->
            val response = pool.submit<String> { cache.get(TopPeriod.WEEK).single() }
            val task = assertNotNull(queue.poll(2, TimeUnit.SECONDS))
            try {
                assertContains(response.get(3, TimeUnit.SECONDS), "пока не готов")
            } finally {
                task.run()
            }
            assertEquals(listOf("loaded"), cache.get(TopPeriod.WEEK))
        }
    }

    @Test
    fun bothMessagesAreTimestampedDuringOneSlowRefresh() {
        val queue = java.util.ArrayDeque<Runnable>()
        var round = 0
        val cache = TopCache(Executor { if (round == 0) it.run() else queue.add(it) }, clock) { _, _ ->
            if (round++ == 0) listOf("рост", "падение") else listOf("новые")
        }
        cache.get(TopPeriod.DAY)
        now = now.plusSeconds(120)
        repeat(16) {
            val messages = cache.get(TopPeriod.DAY)
            assertEquals(listOf("рост", "падение"), messages.map { it.substringBefore("\n") })
            messages.forEach { assertContains(it, "15.12.2026 02:15:00 МСК") }
        }
        assertEquals(1, queue.size)
        queue.remove().run()
        assertEquals(listOf("новые"), cache.get(TopPeriod.DAY))
    }

    @Test
    fun failureKeepsPreviousResultAndDoesNotBlockOtherPeriods() {
        var fail = false
        val cache = TopCache(direct, clock) { period, _ ->
            if (fail && period == TopPeriod.WEEK) error("Unavailable")
            listOf("OK")
        }
        cache.refreshDue()
        now = now.plusSeconds(7200)
        fail = true
        assertFailsWith<IllegalStateException> { cache.refreshDue() }
        fail = false
        assertContains(cache.get(TopPeriod.WEEK).single(), "15.12.2026 02:15:00 МСК")
        assertEquals(listOf("OK"), cache.get(TopPeriod.MONTH))
        now = now.plusSeconds(30)
        cache.refreshDue()
        assertEquals(listOf("OK"), cache.get(TopPeriod.WEEK))
    }

    @Test
    fun invalidatedDataCannotBeRepublished() {
        lateinit var cache: TopCache
        var first = true
        cache = TopCache(direct, clock) { _, _ ->
            if (first) {
                first = false
                cache.invalidate()
                listOf("old")
            } else listOf("new")
        }
        assertContains(cache.get(TopPeriod.DAY).single(), "пока не готов")
        assertEquals(listOf("new"), cache.get(TopPeriod.DAY))
    }
}
