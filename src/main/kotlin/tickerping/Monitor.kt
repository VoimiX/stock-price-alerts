package tickerping

import java.time.Instant

internal fun storePrices(cursor: QuoteCursor, fresh: List<Quote>, oldest: Long) = transaction {
    val symbol = cursor.symbol
    val id = stockId(symbol)
    save(id, fresh)
    val triggered = evaluate(symbol, id, cursor.recovering)
    if (cursor.recovering) completeTicker(symbol, id, triggered)
    // Keep the last known close at the month boundary, including across trading breaks.
    change("""delete from prices where stock_id=? and ts < (
        select max(ts) from prices where stock_id=? and ts<=?
    )""", id, id, oldest)
}

fun startMonitor() {
    syncStockLists()
    val loaders = listOf(MoexQuoteLoader, UsQuoteLoader).filter { it.market in Market.enabled }
    for (loader in loaders) loop("prices-${loader.market}", 60000, timeoutSeconds = 300) {
        val now = Instant.now()
        val oldest = now.minusSeconds(TopPeriod.MONTH.days * 86400).epochSecond
        val cursors = transaction {
            val recovering = prepareRecovery(loader.market, now.epochSecond)
            latestPrices(loader.market).map { (symbol, latest) ->
                // Request a spare week on cold start or after a gap longer than the ranking window.
                val since = if (latest == null || latest < oldest) oldest - 7L * 86400 else latest
                QuoteCursor(symbol, since, symbol in recovering)
            }
        }
        val result = loader.load(cursors, now, oldest)
        val finished = Instant.now().epochSecond
        if (result == null) {
            transaction { recordAvailability(loader.market, false, finished) }
            return@loop
        }
        transaction {
            if (cursors.any { it.recovering }) finishRecovery(loader.market, now.epochSecond)
            result.sourceAvailable?.let { recordAvailability(loader.market, it, finished) }
            recordPoll(loader.market, cursors.size, result, finished)
        }
    }
}
