package tickerping

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import tickerping.persistence.change
import tickerping.persistence.transaction
import tickerping.health.metricHistory
import tickerping.health.saveMetrics

class MetricHistoryTest : PostgresTest() {
    @Test fun databaseChangeUsesDayOldSampleEvenOnHourlyChart() {
        transaction {
            change("""insert into metric_samples(ts,db_bytes,active,hits,misses)
                values (?,10000,0,0,0),(?,12000,0,0,0),(?,9000,0,0,0)""",
                start, start + 86399, start + 86401)
        }
        assertNull(metricHistory("1h", start + 86399)!!["dbChange24h"])
        for (range in listOf("1h", "30d")) {
            assertEquals(-1000L, metricHistory(range, start + 86401)!!["dbChange24h"])
        }
        assertNull(metricHistory("1h", start + 86600)!!["dbChange24h"])
    }

    @Test fun maximumCanMatchP95ForSmallSamples() {
        saveMetrics(start, 0, 0, 0, mapOf(3 to 2L, 7 to 1L, 19 to 2L))
        val points = metricHistory("1h", start)!!["points"] as List<*>
        val p = points.single() as Map<*, *>
        assertEquals(listOf(7, 19, 19), listOf(p["p50"], p["p95"], p["max"]))
    }

    @Test fun aggregatesRawCountsAndPreservesEmptyIntervals() {
        saveMetrics(start, 1, 1, 0, mapOf(1 to 94L))
        saveMetrics(start + 60, 3, 0, 3, mapOf(10 to 5L, 80 to 1L))
        saveMetrics(start + 300, 0, 0, 0, emptyMap())
        val points = metricHistory("6h", start + 301)!!["points"] as List<*>
        val p = points.first() as Map<*, *>
        assertEquals(3, p["active"])
        assertEquals(25.0, (p["cache"] as Number).toDouble())
        assertEquals(listOf(1, 10, 80), listOf(p["p50"], p["p95"], p["max"]))
        val empty = points.last() as Map<*, *>
        assertNull(empty["cache"])
        assertNull(empty["p50"])
        assertNull(empty["max"])
        assertNull(metricHistory("other"))
    }
}
