package tickerping.health

import java.time.Duration
import java.time.Instant
import tickerping.config.appConfig
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.scheduler.loop

internal data class DatabaseStorage(
    val sizeBytes: Long,
    val pricesTableBytes: Long,
    val pricesIndexBytes: Long,
    val quoteCount: Long?,
    val measuredAt: String
)

internal class DatabaseMetricsCollector(private val measure: () -> DatabaseStorage) {
    @Volatile
    var snapshot: DatabaseStorage? = null
        private set

    fun refresh() {
        snapshot = measure()
    }
}

internal val storageMetrics = DatabaseMetricsCollector(::measureStorage)

internal fun startDatabaseMetrics() {
    val interval = appConfig.storageInterval
    loop("database-metrics", interval.toMillis(), timeoutSeconds = interval.plusMinutes(6).seconds,
        retryDelay = Duration.ofMinutes(5).toMillis(), action = storageMetrics::refresh)
}

private fun measureStorage(): DatabaseStorage =
    transaction {
        isReadOnly = true
        createStatement().use { it.execute("set local statement_timeout = '10s'") }
        rows("""select pg_database_size(current_database()), pg_table_size('tp.prices'),
            pg_indexes_size('tp.prices'), reltuples::bigint
            from pg_catalog.pg_class where oid = 'tp.prices'::regclass""") {
            DatabaseStorage(it.getLong(1), it.getLong(2), it.getLong(3), it.getLong(4).takeIf { count -> count >= 0 },
                Instant.now().toString())
        }.single()
    }
