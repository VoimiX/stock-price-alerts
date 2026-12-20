package tickerping.monitoring

import java.time.Instant
import tickerping.market.Market
import tickerping.market.Quote
import tickerping.market.QuoteCursor
import tickerping.market.moex.MoexQuoteLoader
import tickerping.market.syncStockLists
import tickerping.market.us.UsQuoteLoader
import tickerping.persistence.evaluate
import tickerping.persistence.latestPrices
import tickerping.persistence.save
import tickerping.persistence.rows
import tickerping.ranking.mainSession
import tickerping.ranking.nextTurnoverBatch
import tickerping.ranking.weekSeconds
import tickerping.persistence.stockId
import tickerping.persistence.transaction
import tickerping.ranking.TopPeriod
import tickerping.scheduler.loop

internal fun storePrices(cursor: QuoteCursor, fresh: List<Quote>) = transaction {
    val symbol = cursor.symbol
    val id = stockId(symbol)
    save(id, fresh)
    val triggered = evaluate(symbol, id, cursor.recovering)
    if (cursor.recovering) completeTicker(symbol, id, triggered)
}

fun startMonitor() {
    syncStockLists()
    val loaders = listOf(MoexQuoteLoader, UsQuoteLoader).filter { it.market in Market.enabled }
    for (loader in loaders) loop("prices-${loader.market}", 60000, timeoutSeconds = 300) {
        val now = Instant.now()
        val oldest = now.minusSeconds(TopPeriod.MONTH.days * 86400).epochSecond
        val cursors = transaction {
            val recovering = prepareRecovery(loader.market, now.epochSecond)
            // Limit historical turnover downloads to two tickers per MOEX poll.
            val weekly = if (loader.market == Market.MOEX) nextTurnoverBatch() else emptySet()
            val session = mainSession(now)
            val replay = if (loader.market == Market.MOEX) rows("""
                select s.symbol from stocks s where s.market='MOEX' and
                (select p.turnover is null from prices p where p.stock_id=s.id and p.ts>? and p.ts<=?
                    order by p.ts limit 1)""", session.start, minOf(session.end, now.epochSecond)) {
                Market.MOEX.symbol(it.getString(1))
            }.toSet() else emptySet()
            latestPrices(loader.market).map { (symbol, latest) ->
                // Request a spare week on cold start or after a gap longer than the ranking window.
                val since = if (latest == null || latest < oldest) oldest - 7L * 86400 else latest
                val from = when (symbol) {
                    in weekly -> minOf(since, now.epochSecond - weekSeconds)
                    in replay -> minOf(since, session.start)
                    else -> since
                }
                QuoteCursor(symbol, from, symbol in recovering)
            }
        }
        val result = loader.load(cursors, now)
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
