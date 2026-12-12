package tickerping

import java.sql.SQLException
import kotlin.test.*
import tickerping.health.DatabaseMetricsCollector
import tickerping.health.DatabaseStorage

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
