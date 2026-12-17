package tickerping

import java.sql.SQLException
import kotlin.test.*
import tickerping.health.DatabaseMetricsCollector
import tickerping.health.DatabaseStorage
import tickerping.health.storageMetrics
import tickerping.persistence.transaction

class DatabaseMetricsTest {
    @Test
    fun readsNeverLoadAndFailedRefreshKeepsOriginalTimestamp() {
        var next: DatabaseStorage? = null
        var calls = 0
        val collector = DatabaseMetricsCollector {
            calls++
            next ?: throw SQLException("timeout")
        }
        assertFailsWith<SQLException> { collector.refresh() }
        assertNull(collector.snapshot)
        val first = DatabaseStorage(100, 50, 20, 10, "2026-12-11T22:00:00Z")
        next = first
        collector.refresh()
        next = null
        repeat(2) { assertFailsWith<SQLException> { collector.refresh() } }
        repeat(5) { assertEquals(first, collector.snapshot) }
        assertEquals(4, calls)
        next = first.copy(quoteCount = 15, measuredAt = "2026-12-11T23:00:05Z")
        collector.refresh()
        assertEquals(next, collector.snapshot)
    }
}

class StorageEstimateTest : PostgresTest() {
    @Test
    fun usesCatalogEstimateEvenWhenActualCountChanges() {
        storageMetrics.refresh()
        assertNull(storageMetrics.snapshot!!.quoteCount)
        watch()
        ingest(quote(0, "100"))
        transaction { createStatement().use { it.execute("analyze tp.prices") } }
        ingest(quote(1, "101"))
        storageMetrics.refresh()
        assertEquals(1L, storageMetrics.snapshot!!.quoteCount)
    }
}
