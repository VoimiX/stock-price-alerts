package tickerping

import java.time.Instant

internal object UsQuoteLoader : QuoteLoader {
    override val market = Market.US

    override fun load(cursors: List<QuoteCursor>, now: Instant, oldest: Long): LoadResult {
        var updated = 0
        var failed = 0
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
                        val key = market.symbol(symbol)
                        transaction { save(stockId(key), quotes) }
                        if (quotes.any { it.end > positions.getValue(key) }) advanced.add(key)
                    }
                    batch.forEach { storePrices(it, emptyList(), oldest) }
                } catch (e: Exception) {
                    failed += batch.size
                    System.err.println("US batch ${batch.first().symbol}: ${e.javaClass.simpleName}")
                }
                updated += advanced.size
            }
        }
        return LoadResult(updated, failed)
    }
}
