package tickerping

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.*
import tickerping.http.json
import tickerping.http.sendPhoto
import tickerping.market.Quote
import tickerping.market.moex.moexQuotes
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.save
import tickerping.persistence.stockId
import tickerping.persistence.transaction
import tickerping.ranking.*
import tickerping.telegram.command.menu

class HeatmapTest : PostgresTest() {
    private val open = Instant.parse("2026-12-18T06:00:00Z")
    private val weekend = open.plusSeconds(86400)

    @Test
    fun sessionUsesTurnoverAndIncludesSmallMoves() {
        watch()
        watch("MOEX:GAZP")
        val candles = moexQuotes(symbol, open, open.plusSeconds(36000)) { url ->
            assertContains(url, "columns=begin,close,open,value")
            json.readTree("""[["2026-12-18 09:00:00",102,100,1500],["2026-12-18 18:59:00",100.5,102,2500]]""")
        }
        transaction {
            val id = stockId(symbol)
            val previous = Quote(open.epochSecond - 14 * 3600, 100.toBigDecimal())
            save(id, listOf(previous, Quote(open.epochSecond, 999.toBigDecimal()), candles.first().copy(turnover=null),
                Quote(open.epochSecond+36060, 999.toBigDecimal())))
            assertTrue(readMarketMap(weekend).tiles.isEmpty())
            repeat(2) { save(id, candles) }
            save(stockId("MOEX:GAZP"), listOf(previous, candles.first().copy(price=97.toBigDecimal())))
            val live = readMarketMap(open.plusSeconds(60))
            assertFalse(live.caption.contains("⚠"))
            assertEquals(2.0, live.tiles.first { it.ticker=="SBER" }.percent)
            val map = readMarketMap(weekend)
            assertEquals(listOf(MapTile("SBER", 4000.0, .5), MapTile("GAZP", 1500.0, -3.0)), map.tiles)
            assertContains(map.caption, "⚠️")
            assertContains(map.caption, "18.12.2026")
            assertNull(map.coverage)
            assertFalse("На карте" in map.caption)
            assertContains(map.caption, "Площадь — оборот")
            val partial = map.copy(watched = 3)
            assertEquals("2 из 3 акций", partial.coverage)
            assertContains(partial.caption, "На карте 2 из 3 акций.")
            assertContains(partial.caption, "пропущены")
            assertEquals("19:00", map.time)
            assertNotNull(enqueueMap(42, weekend, MapSnapshot(live, byteArrayOf(1))))
        }
        assertTrue(messages().isEmpty())
    }

    @Test
    fun mondayMapIncludesGapAndIgnoresEveningAndWeekendTurnover() {
        watch()
        val monday = open.plusSeconds(3 * 86400)
        val fridayClose = open.epochSecond + 36000
        transaction {
            val id = stockId(symbol)
            fun candle(ts: Long, price: Int) = Quote(ts, price.toBigDecimal(), 306.toBigDecimal(), 500.toBigDecimal())
            save(id, listOf(candle(fridayClose - 86400, 260), candle(fridayClose + 60, 310),
                candle(weekend.epochSecond + 60, 311), candle(monday.epochSecond, 309),
                candle(monday.epochSecond + 60, 303)))
            val now = monday.plusSeconds(60)
            assertTrue(readMarketMap(now).tiles.isEmpty())
            save(id, listOf(candle(fridayClose - 60, 299), candle(fridayClose, 300)))
            val map = readMarketMap(now)
            assertEquals(listOf(MapTile("SBER", 500.0, 1.0)), map.tiles)
            assertContains(map.caption, "закрытия предыдущей основной сессии")
        }
    }

    @Test
    fun weeklyMapUsesRollingWindowAndSkipsIncompleteStocks() {
        for (role in listOf(false, true)) assertTrue(menu(role).any { it.name == "/map_week" })
        watch()
        watch("MOEX:GAZP")
        val end = weekend.epochSecond
        val start = end - 7 * 86400L
        fun candle(ts: Long, price: String, value: Int?) =
            Quote(ts, price.toBigDecimal(), 80.toBigDecimal(), value?.toBigDecimal())
        transaction {
            assertContains(requireNotNull(enqueueRollingMap(42, TopPeriod.WEEK, null)), "/map_week через 15 минут")
            save(stockId(symbol), listOf(candle(start, "100", 9000), candle(start+60, "105", 500),
                candle(end, "100.5", 800), candle(end+60, "90", 10000)))
            val gazp = stockId("MOEX:GAZP")
            save(gazp, listOf(candle(start-60, "50", null), candle(start+60, "49", null), candle(end, "48", 1000)))
            val missing = mutableListOf<String>()
            val partial = readRollingMap(TopPeriod.WEEK, weekend, missing)
            assertEquals(listOf("MOEX:GAZP"), missing)
            assertEquals(listOf(MapTile("SBER", 1300.0, 0.5)), partial.tiles)
            assertContains(partial.caption, "1 из 2")
            save(gazp, listOf(candle(start+60, "49", 500)))
            val full = readRollingMap(TopPeriod.WEEK, weekend)
            assertEquals(listOf(MapTile("GAZP", 1500.0, -4.0), MapTile("SBER", 1300.0, 0.5)), full.tiles)
            assertNull(full.coverage)
            assertContains(full.caption, "7 дней")
            assertFalse("⚠" in full.caption)
            val snapshot = MapSnapshot(full, renderMap(full))
            assertNotNull(enqueueMap(42, weekend, snapshot))
            assertNull(enqueueRollingMap(42, TopPeriod.WEEK, snapshot))
        }
        assertEquals(1, messages().size)
    }

    @Test
    fun monthlyMapUsesThirtyDaysAndSeparateSnapshot() {
        for (role in listOf(false, true)) assertTrue(menu(role).any { it.name == "/map_month" })
        watch()
        val end = weekend.epochSecond
        val start = end - 30 * 86400L
        fun candle(ts: Long, price: Int, amount: Int?) =
            Quote(ts, price.toBigDecimal(), turnover = amount?.toBigDecimal())
        transaction {
            val id = stockId(symbol)
            save(id, listOf(candle(start, 100, 999), candle(start+60, 110, null),
                candle(end, 105, 300), candle(end+60, 200, 999)))
            val missing = mutableListOf<String>()
            assertTrue(readRollingMap(TopPeriod.MONTH, weekend, missing).tiles.isEmpty())
            assertEquals(listOf(symbol), missing)
            val week = readRollingMap(TopPeriod.WEEK, weekend)
            assertEquals(300.0, week.tiles.single().turnover)
            assertContains(requireNotNull(enqueueRollingMap(42, TopPeriod.MONTH, MapSnapshot(week, byteArrayOf(1)))), "/map_month")
            save(id, listOf(candle(start+60, 110, 700)))
            val month = readRollingMap(TopPeriod.MONTH, weekend)
            assertEquals(listOf(MapTile("SBER", 1000.0, 5.0)), month.tiles)
            assertContains(month.caption, "30 дней")
            assertFalse("7 дней" in month.caption)
            assertNull(enqueueRollingMap(42, TopPeriod.MONTH, MapSnapshot(month, renderMap(month))))
        }
        assertEquals(1, messages().size)
    }

    @Test
    fun hourlyTotalsMatchRawCandlesAcrossPartialHoursBackfillsAndCleanup() {
        transaction {
            val id = stockId(symbol)
            val t = open.epochSecond
            fun candle(offset: Long, amount: Int?) =
                Quote(t + offset, 100.toBigDecimal(), turnover = amount?.toBigDecimal())
            val quotes = listOf(candle(0, 999), candle(60, 10), candle(3540, null), candle(3600, 30),
                candle(3660, 40), candle(7200, 50), candle(7260, 60), candle(7320, 70), candle(14400, null))
            fun checkRanges() {
                for ((lo, hi) in listOf(0 to 0, 0 to 3600, 60 to 3599, 0 to 7200, 60 to 7260,
                    3599 to 7201, 3600 to 7260, 7201 to 7319, 7200 to 10800, 10800 to 14400)) {
                    val matches = rows("""select a.amount is not distinct from sum(p.turnover)
                            and a.incomplete is not distinct from bool_or(p.turnover is null) filter (where p.ts is not null)
                        from map_turnover(?, ?, ?) a
                        left join prices p on p.stock_id=? and p.ts>? and p.ts<=?
                        group by a.amount, a.incomplete""", id, t+lo, t+hi, id, t+lo, t+hi) {
                        it.getBoolean(1)
                    }.single()
                    assertTrue(matches, "Range ($lo, $hi]")
                }
            }
            repeat(2) { save(id, quotes) }
            checkRanges()
            repeat(2) { save(id, listOf(candle(3540, 20))) }
            checkRanges()
            change("delete from prices where stock_id=? and ts<?", id, t+3660)
            checkRanges()
            change("truncate prices")
            checkRanges()
        }
    }

    @Test
    fun pngReachesTelegramAsMultipart() {
        for (role in listOf(false,true)) assertTrue(menu(role).any { it.name=="/map" })
        val session = mainSession(weekend)
        val data = MarketMap(session, session.end, listOf(MapTile("SBER", 1e9, 2.0)), 1)
        val png = renderMap(data)
        val image = ImageIO.read(png.inputStream())
        assertEquals(1500, image.width)
        assertEquals(tileColor(2.0).rgb, image.getRGB(100,300))
        assertEquals(tileColor(2.0).rgb, image.getRGB(750, 1450))
        assertTrue(tileColor(-2.0).red > tileColor(-2.0).green)
        transaction { assertNull(enqueueMap(42, weekend, MapSnapshot(data,png))) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var payload = byteArrayOf()
        server.createContext("/sendPhoto") { ex ->
            payload = ex.requestBody.readBytes()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write("""{"ok":true}""".toByteArray()) }
        }
        server.start()
        try {
            deliverNext {
                assertEquals("42", it.chatId)
                val response = sendPhoto("http://127.0.0.1:" + server.address.port + "/sendPhoto",
                    requireNotNull(it.chatId), it.body, requireNotNull(it.photo))
                assertTrue(response["ok"].asBoolean())
            }
            assertTrue(messages().isEmpty())
            assertContains(payload.decodeToString(), "name=\"chat_id\"\r\n\r\n42")
            assertContains(payload.decodeToString(), data.caption)
            assertContains(payload.toString(Charsets.ISO_8859_1), png.toString(Charsets.ISO_8859_1))
        } finally { server.stop(0) }
    }
}
