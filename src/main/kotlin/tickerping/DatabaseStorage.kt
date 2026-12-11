package tickerping

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Ticker
import java.sql.SQLException
import java.time.Duration
import java.time.Instant

internal data class DatabaseStorage(
    val sizeBytes: Long,
    val pricesTableBytes: Long,
    val pricesIndexBytes: Long,
    val quoteCount: Long,
    val measuredAt: String
)

internal class StorageCache(ticker: Ticker = Ticker.systemTicker()) {
    private val cache = Caffeine.newBuilder()
        .ticker(ticker)
        .expireAfterWrite(Duration.ofHours(1))
        .build<Unit, DatabaseStorage>()

    fun get(load: () -> DatabaseStorage): DatabaseStorage? = try {
        cache.get(Unit) { load() }
    } catch (e: SQLException) {
        System.err.println("Database storage metrics unavailable (SQLState ${e.sqlState})")
        null
    }
}

private val storageCache = StorageCache()

internal fun databaseStorage() = storageCache.get {
    // Keep an optional metrics timeout isolated from the live database check.
    transaction {
        isReadOnly = true
        createStatement().use { it.execute("set local statement_timeout = '2s'") }
        rows("""select pg_database_size(current_database()), pg_table_size('public.prices'),
            pg_indexes_size('public.prices'), count(*) from public.prices""") {
            DatabaseStorage(it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4), Instant.now().toString())
        }.single()
    }
}
