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
    @Volatile
    private var lastSuccessful: DatabaseStorage? = null

    private val cache = Caffeine.newBuilder()
        .ticker(ticker)
        .expireAfterWrite(Duration.ofHours(1))
        .build<Unit, DatabaseStorage>()

    fun get(load: () -> DatabaseStorage): DatabaseStorage? = try {
        cache.get(Unit) { load().also { lastSuccessful = it } }
    } catch (e: SQLException) {
        log.warn("Недоступна статистика PostgreSQL", e)
        lastSuccessful
    }
}

private val storageCache = StorageCache()

internal fun databaseStorage() = storageCache.get {
    // Keep an optional metrics timeout isolated from the live database check.
    transaction {
        isReadOnly = true
        createStatement().use { it.execute("set local statement_timeout = '10s'") }
        rows("""select pg_database_size(current_database()), pg_table_size('tp.prices'),
            pg_indexes_size('tp.prices'), count(*) from tp.prices""") {
            DatabaseStorage(it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4), Instant.now().toString())
        }.single()
    }
}
