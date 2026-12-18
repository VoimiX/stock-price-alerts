package tickerping

import java.time.Instant
import kotlin.test.*
import tickerping.http.json
import tickerping.market.Quote
import tickerping.market.moex.moexQuotes
import tickerping.persistence.save
import tickerping.persistence.stockId
import tickerping.persistence.transaction
import tickerping.ranking.*
import tickerping.telegram.command.*

class MainSessionTest : PostgresTest() {
    private val open = Instant.parse("2026-12-18T06:00:00Z")
    private fun report(seconds: Long) = transaction { topMovers(TopPeriod.SESSION, open.plusSeconds(seconds)) }

    @Test
    fun mainSessionUsesOpeningTradeAndExcludesOtherSessions() {
        watch()
        watch("MOEX:GAZP")
        val first = moexQuotes(symbol, open, open.plusSeconds(60)) { url ->
            assertContains(url, "candles.columns=begin,close,open")
            json.readTree("""[["2026-12-18 09:00:00",102,100]]""")
        }
        fun price(offset: Long, value: Int) = Quote(open.epochSecond + offset, value.toBigDecimal())
        transaction {
            save(stockId(symbol), listOf(price(0, 800), first.single(), price(3600, 103),
                price(36000, 105), price(36060, 1), price(90000, 3)))
            save(stockId("MOEX:GAZP"), listOf(price(60, 100), price(3600, 99)))
        }
        val active = report(3600)
        assertContains(active.first(), "SBER  +3,00%")
        assertContains(active.last(), "GAZP  -1,00%")
        assertTrue(active.none { "⚠" in it })
        for (time in listOf(36000L, 90000L, 3 * 86400L - 1)) {
            val closed = report(time)
            assertEquals(2, closed.size)
            assertTrue(closed.all { it.startsWith("⚠️") && "18.12.2026" in it })
            assertContains(closed.first(), "100 ₽ → 105 ₽")
            assertContains(closed.last(), "закрытия первой минуты")
        }
        assertContains(report(3 * 86400).single(), "котировок пока нет")
    }

    @Test
    fun holidaysAndHelpForBothRoles() {
        assertEquals("2026-12-30", mainSession(Instant.parse("2027-01-01T10:00:00Z")).day.toString())
        for (id in listOf(1L, 2L)) {
            val help = transaction { dispatch(CommandContext(id, 1, "/help")).single() }
            assertContains(help, "/top_session — Топ-5 за основную сессию")
            assertContains(help, "с открытия")
            assertContains(help, "⚠️")
        }
    }
}
