package tickerping

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import tickerping.config.AppConfig
import tickerping.market.Market
import tickerping.scheduler.WorkerGroup
import tickerping.telegram.command.menu

class LifecycleTest {
    @Test
    fun stopCancelsPollButLetsActiveWorkFinish() {
        val group = WorkerGroup()
        val ready = CountDownLatch(2)
        val finished = CountDownLatch(2)
        group.launch("poll-test") {
            try {
                group.poll {
                    ready.countDown()
                    Thread.sleep(10000)
                }
            } finally {
                finished.countDown()
            }
        }
        group.launch("work-test") {
            ready.countDown()
            if (group.waitForStop(5000)) finished.countDown()
        }
        try {
            assertTrue(ready.await(3, TimeUnit.SECONDS))
        } finally {
            group.requestStop()
            group.awaitStop(Duration.ofSeconds(2))
        }
        assertEquals(0L, finished.count)
        assertFailsWith<IllegalStateException> { group.launch("late") {} }
    }

    @Test
    fun validatesBeforeStartingWorkers() {
        val defaults = AppConfig.parse(emptyMap())
        assertEquals(setOf(Market.MOEX), defaults.monitoring.markets)
        assertNull(defaults.telegram)
        assertFailsWith<IllegalArgumentException> { AppConfig.parse(mapOf("ENABLED_MARKETS" to "US")) }
        assertFailsWith<IllegalArgumentException> { AppConfig.parse(mapOf("TELEGRAM_TOKEN" to "test")) }
        assertFailsWith<IllegalArgumentException> { AppConfig.parse(mapOf("PRICE_RETENTION_DAYS" to "5")) }
    }

    @Test
    fun menuFiltersByRole() {
        val guest = menu(false).map { it.name }
        val admin = menu(true).map { it.name }
        assertEquals("/health", admin.first())
        assertEquals("/feedback", guest[guest.indexOf("/status") + 1])
        assertFalse("/feedback" in admin)
        assertTrue(listOf("/health", "/errors", "/watch", "/remove", "/reply", "/inbox", "/user_stats")
            .all { it in admin && it !in guest })
    }
}
