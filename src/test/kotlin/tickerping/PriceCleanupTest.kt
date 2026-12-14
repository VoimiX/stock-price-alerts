package tickerping

import java.time.Instant
import kotlin.test.*
import tickerping.config.priceRetentionDays
import tickerping.market.Quote
import tickerping.persistence.cleanupPrices
import tickerping.persistence.rows
import tickerping.persistence.save
import tickerping.persistence.stockId
import tickerping.persistence.transaction
import tickerping.ranking.TopPeriod
import tickerping.ranking.topMovers
import tickerping.telegram.command.CommandContext
import tickerping.telegram.command.dispatch

class PriceCleanupTest : PostgresTest() {
    private val now = Instant.ofEpochSecond(start + 45L * 86400)

    private fun timestamps(ticker: String) = transaction {
        rows("select ts from prices where stock_id=? order by ts", stockId(ticker)) { it.getLong(1) }
    }

    @Test
    fun cleansActiveRemovedAndDisabledStocksWithoutPolling() {
        val removed = "MOEX:GAZP"
        val disabled = "US:NVDA"
        watch()
        watch(removed)
        transaction { dispatch(CommandContext(1, 1, "/remove $removed 24h")).orEmpty() }
        val tickers = listOf(symbol, removed, disabled)
        for (ticker in tickers) {
            transaction {
                save(stockId(ticker), listOf(-1L, 0L, 1L).map { Quote(start + it, "100".toBigDecimal()) })
            }
        }
        repeat(2) { cleanupPrices(now, priceRetentionDays(null)) }
        for (ticker in tickers) assertEquals(listOf(start, start + 1), timestamps(ticker))
        assertTrue(messages().isEmpty())
    }

    @Test
    fun pollingKeepsHistoryUntilConfiguredCleanup() {
        watch()
        ingest(quote(-1, "100"), quote(0, "100"), quote(1, "100"), quote(45 * 1440, "100"))
        assertEquals(4, timestamps(symbol).size)
        cleanupPrices(now, priceRetentionDays("60"))
        assertEquals(4, timestamps(symbol).size)
        cleanupPrices(now, priceRetentionDays("40"))
        assertEquals(listOf(now.epochSecond), timestamps(symbol))
    }

    @Test
    fun keepsMonthlyReferenceAcrossWeekendAndDropsFullyExpiredHistory() {
        watch()
        val monday = Instant.ofEpochSecond(start + 33L * 86400)
        ingest(quote(0, "100"), quote(33 * 1440, "105"))
        transaction { save(stockId("US:NVDA"), listOf(quote(-20 * 1440, "99"))) }
        cleanupPrices(monday, 45)
        assertTrue(timestamps("US:NVDA").isEmpty())
        assertContains(transaction { topMovers(TopPeriod.MONTH, monday) }.single(), "SBER  +5,00%")
    }
}

class RetentionConfigTest {
    @Test
    fun defaultsToFortyFiveAndRejectsUnsafeValues() {
        assertEquals(45, priceRetentionDays(null))
        assertEquals(30, priceRetentionDays("30"))
        for (value in listOf("", "abc", "-1", "0", "29", "45.5", "99999999999")) {
            assertFailsWith<IllegalArgumentException> { priceRetentionDays(value) }
        }
    }
}
