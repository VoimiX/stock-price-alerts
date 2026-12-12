package tickerping.market.us

import java.time.Instant
import tickerping.logging.log
import tickerping.market.Market
import tickerping.market.QuoteCursor
import tickerping.market.QuoteLoader
import tickerping.monitoring.LoadResult
import tickerping.monitoring.storePrices
import tickerping.persistence.save
import tickerping.persistence.stockId
import tickerping.persistence.transaction

internal object UsQuoteLoader : QuoteLoader {
    override val market = Market.US

    override fun load(cursors: List<QuoteCursor>, now: Instant): LoadResult {
        var updated = 0
        var failed = 0
        var sourceAvailable: Boolean? = null
        val end = now.minusSeconds(960)
        for (day in cursors.groupBy { it.since / 86400 }.values) {
            for (batch in day.chunked(50)) {
                val start = Instant.ofEpochSecond(batch.minOf { it.since } - 60)
                if (start > end) continue
                val positions = batch.associate { it.symbol to it.since }
                val advanced = mutableSetOf<String>()
                try {
                    val symbols = batch.map { it.symbol.substringAfter(':') }
                    // Commit each page separately to bound memory during the initial backfill.
                    usPages(symbols, start, end) { symbol, quotes ->
                        sourceAvailable = true
                        val key = market.symbol(symbol)
                        transaction { save(stockId(key), quotes) }
                        if (quotes.any { it.end > positions.getValue(key) }) advanced.add(key)
                    }
                    sourceAvailable = true
                    batch.forEach { storePrices(it, emptyList()) }
                } catch (e: Exception) {
                    if (e is InterruptedException) throw e
                    if (sourceAvailable == null && e !is java.sql.SQLException) sourceAvailable = false
                    failed += batch.size
                    log.warn("Ошибка загрузки группы ${batch.first().symbol}", e)
                }
                updated += advanced.size
            }
        }
        return LoadResult(updated, failed, sourceAvailable)
    }
}
