package tickerping

import java.time.Instant
import kotlin.test.*
import tickerping.notification.OutgoingMessage
import tickerping.persistence.transaction
import tickerping.ranking.*

class DailyIndicatorsTest {
    @Test
    fun rsiUsesFourteenChangesThenWilderSmoothing() {
        val series = List(15) { 100.0 + it % 2 }
        assertNull(dailyIndicators(series.dropLast(1)).rsi)
        assertEquals(50.0, dailyIndicators(series).rsi!!, 1e-8)
        assertEquals(53.57142857, dailyIndicators(series + 101.0).rsi!!, 1e-7)
        assertEquals(100.0, dailyIndicators(List(15) { it + 1.0 }).rsi)
        assertEquals(0.0, dailyIndicators(List(15) { 20.0 - it }).rsi)
        assertNull(dailyIndicators(List(20) { 100.0 }).rsi)
    }

    @Test
    fun bandsUseLastTwentyPricesAndPopulationDeviation() {
        val series = List(20) { if (it % 2 == 0) 99.0 else 101.0 }
        assertNull(dailyIndicators(series.drop(1)).bands)
        assertEquals(Bands(98.0, 102.0), dailyIndicators(listOf(800.0) + series).bands)
        assertEquals(Bands(100.0, 100.0), dailyIndicators(List(20) { 100.0 }).bands)
    }
}

class RankingIndicatorsTest : PostgresTest() {
    @Test
    fun showsDailyValuesAndKeepsTickerLink() {
        watch()
        val prices = (0..19).flatMap { day ->
            listOf(quote(day * 1440, "67"), quote(day * 1440 + 1, if (day % 2 == 0) "99" else "101"))
        }
        ingest(*(prices + quote(19 * 1440 + 2, "200")).toTypedArray())
        val at = Instant.ofEpochSecond(start + 19 * 86400 + 60)
        val text = transaction { topMovers(TopPeriod.DAY, at) }
        assertContains(text, "MOEX:SBER  +2,02%\nRSI(14) 53,1 · BB(20, 2) 98,00–102,00 ₽")
        val payload = OutgoingMessage(text, null, null, null, null).telegramPayload("1")
        assertContains(payload["entities"].toString(), "stocks/SBER/")
    }
}
