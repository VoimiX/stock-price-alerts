package tickerping

import java.sql.SQLException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StorageCacheTest {
    @Test
    fun expiresOneHourAfterWriteEvenWhenRead() {
        var seconds = 0L
        val cache = StorageCache { TimeUnit.SECONDS.toNanos(seconds) }
        fun read() = cache.get { DatabaseStorage(100, 50, 20, seconds, "2026-12-11T22:00:00Z") }
        assertEquals(0L, read()?.quoteCount)
        seconds = 3599
        assertEquals(0L, read()?.quoteCount)
        seconds = 3600
        assertEquals(3600L, read()?.quoteCount)
    }

    @Test
    fun failedRefreshKeepsOriginalMeasurementUntilRetrySucceeds() {
        var seconds = 0L
        val cache = StorageCache { TimeUnit.SECONDS.toNanos(seconds) }
        val original = DatabaseStorage(100, 50, 20, 10, "2026-12-11T22:00:00Z")
        assertEquals(original, cache.get { original })
        seconds = 3600
        repeat(2) {
            assertEquals(original, cache.get { throw SQLException("timeout") })
        }
        val fresh = original.copy(quoteCount = 15, measuredAt = "2026-12-11T23:00:05Z")
        seconds += 5
        assertEquals(fresh, cache.get { fresh })
        assertEquals(fresh, cache.get { error("Unexpected refresh") })
        seconds += 3600
        assertEquals(fresh, cache.get { throw SQLException("timeout") })
    }

    @Test
    fun failedMeasurementCanBeRetried() {
        val cache = StorageCache()
        assertNull(cache.get { throw SQLException("timeout") })
        val sample = DatabaseStorage(100, 50, 20, 10, "2026-12-11T22:00:00Z")
        assertEquals(sample, cache.get { sample })
    }
}
