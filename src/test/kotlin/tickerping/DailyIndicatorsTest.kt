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
    fun emaStartsWithTwentyDayMeanAndWeightsNewPrices() {
        val series = List(20) { if (it % 2 == 0) 99.0 else 101.0 }
        assertNull(dailyIndicators(series.drop(1)).ema)
        assertEquals(100.0, dailyIndicators(series).ema)
        assertEquals(102.0, dailyIndicators(series + 121.0).ema!!, 1e-10)
        assertEquals(101.0, dailyIndicators(series + 121.0 + 91.5).ema!!, 1e-10)
    }

    @Test
    fun comparesLatestPriceWithEma() {
        assertEquals("", dailyIndicators(emptyList()).description())
        assertEquals("EMA(20) 100,00 ₽\nЦена на уровне EMA", dailyIndicators(List(20) { 100.0 }).description())
        val falling = List(20) { if (it % 2 == 0) 101.0 else 99.0 }
        assertContains(dailyIndicators(falling).description(), "Цена ниже EMA на 1,00%")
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
        val text = transaction { topMovers(TopPeriod.DAY, at) }.single()
        assertContains(text, "\nSBER  +2,02%\nRSI(14) 53,1 · EMA(20) 100,00 ₽\nЦена выше EMA на 1,00%")
        val payload = OutgoingMessage(text, null, null, null, null).telegramPayload("1")
        val link = (payload["entities"] as List<*>).single() as Map<*, *>
        assertEquals(text.indexOf("SBER"), link["offset"])
        assertEquals(4, link["length"])
        assertContains(link["url"].toString(), "stocks/SBER/")
    }
}
