package tickerping.market.moex

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import tickerping.logging.correlated
import tickerping.logging.correlationId
import tickerping.logging.log
import tickerping.market.Market
import tickerping.market.QuoteCursor
import tickerping.market.QuoteLoader
import tickerping.monitoring.LoadResult
import tickerping.monitoring.storePrices
import tickerping.scheduler.jobs

internal object MoexQuoteLoader : QuoteLoader {
    override val market = Market.MOEX
    private const val PARALLELISM = 4
    val circuit = MoexCircuit()

    override fun load(cursors: List<QuoteCursor>, now: Instant): LoadResult? {
        if (cursors.isEmpty()) return LoadResult(0, 0)
        val available = circuit.canPoll {
            val end = now.truncatedTo(ChronoUnit.MINUTES)
            moexQuotes(cursors.first().symbol, end.minusSeconds(60), end)
        }
        if (!available) return null

        val pollId = correlationId()
        val tasks = cursors.map { cursor ->
            Callable {
                if (!jobs.stopping && circuit.nextProbe == null) correlated(pollId) { loadTicker(cursor, now) } else LoadResult(0, 0)
            }
        }
        return Executors.newFixedThreadPool(PARALLELISM).use { pool ->
            val results = pool.invokeAll(tasks).map { it.get() }
            // Only completed polls may advance the recovery checkpoint.
            if (jobs.stopping) throw InterruptedException()
            if (circuit.nextProbe != null) null
            else LoadResult(results.sumOf { it.updated }, results.sumOf { it.failed },
                results.any { it.sourceAvailable == true })
        }
    }

    private fun loadTicker(cursor: QuoteCursor, now: Instant): LoadResult {
        var received = false
        return try {
            val quotes = moexQuotes(cursor.symbol, Instant.ofEpochSecond(cursor.since), now, ::loadPage)
            received = true
            storePrices(cursor, quotes)
            LoadResult(if (quotes.isEmpty()) 0 else 1, 0, true)
        } catch (_: PollPaused) {
            LoadResult(0, 0)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            log.warn("Ошибка загрузки ${cursor.symbol}", e)
            LoadResult(0, 1, received)
        }
    }

    private fun loadPage(url: String): com.fasterxml.jackson.databind.JsonNode {
        if (jobs.stopping) throw InterruptedException()
        if (circuit.nextProbe != null) throw PollPaused()
        return try {
            moexPage(url).also { circuit.success() }
        } catch (e: java.io.IOException) {
            circuit.failure(e)
            throw e
        }
    }

    private class PollPaused : Exception()
}
