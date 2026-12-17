package tickerping

import java.time.Instant
import kotlin.test.*
import tickerping.market.Quote
import tickerping.notification.OutgoingMessage
import tickerping.persistence.*
import tickerping.ranking.*
import tickerping.telegram.command.CommandContext
import tickerping.telegram.command.dispatch
import tickerping.telegram.command.menu

class RsiTest : PostgresTest() {
    private fun seed() {
        watch()
        transaction {
            save(stockId(symbol), (14 downTo 1).map {
                Quote(start - it * 86400L, (100 + it % 2).toBigDecimal())
            })
        }
    }

    private fun update(minute: Int, price: String, lag: Long = 0) = transaction {
        val point = quote(minute, price)
        save(stockId(symbol), listOf(point))
        refreshRsi(Instant.ofEpochSecond(point.end + lag))
    }

    private fun report() = transaction { dispatch(CommandContext(2, 1, "/rsi")).single() }

    @Test
    fun inclusiveLevelsAndExitBuffer() {
        assertEquals(RsiZone.LOW, rsiZone(30.0, null))
        assertEquals(RsiZone.LOW, rsiZone(31.99, RsiZone.LOW))
        assertEquals(RsiZone.NORMAL, rsiZone(32.0, RsiZone.LOW))
        assertEquals(RsiZone.HIGH, rsiZone(70.0, RsiZone.NORMAL))
        assertEquals(RsiZone.HIGH, rsiZone(68.01, RsiZone.HIGH))
        assertEquals(RsiZone.NORMAL, rsiZone(68.0, RsiZone.HIGH))
    }

    @Test
    fun firstReadingIsSilentAndPublicReportLinksToChart() {
        assertTrue(menu(false).any { it.name == "/rsi" })
        assertTrue(menu(true).any { it.name == "/rsi" })
        watch()
        update(0, "90")
        assertContains(report(), "Нет данных RSI")
        seed()
        update(1, "90")
        val text = report()
        assertContains(text, "SBER · ")
        val payload = OutgoingMessage(text, null, null, null, "2").telegramPayload("1")
        assertContains(payload["entities"].toString(), "stocks/SBER/")
        assertTrue(messages().isEmpty())
    }

    @Test
    fun transitionsPersistAndDoNotReplay() {
        seed()
        update(0, "100")
        update(1, "90")
        assertContains(messages().single(), "Вход в зону перепроданности")
        initialize()
        update(1, "90")
        update(2, "89")
        assertEquals(1, messages().size)
        update(3, "100")
        update(4, "120")
        update(5, "100")
        assertEquals(listOf("Вход в зону перепроданности", "Выход из зоны перепроданности",
            "Вход в зону перекупленности", "Выход из зоны перекупленности"), messages().map { it.substringBefore('\n') })
    }

    @Test
    fun oldQuotesAreSilentAndMultipleRulesDoNotDuplicateRecipients() {
        seed()
        watch()
        transaction {
            change("insert into watches(symbol, days, threshold) values (?,7,5)", symbol)
            change("""insert into bot_users(telegram_id, created_at, last_active_at, is_blocked)
                values (5,now(),now(),false),(6,now(),now(),true)""")
        }
        update(0, "100")
        update(1, "90", 3600)
        assertTrue(messages().isEmpty())
        update(62, "100")
        assertEquals(listOf(0L, 5L), transaction {
            rows("select coalesce(chat_id,0) from messages order by id") { it.getLong(1) }
        })
    }

    @Test
    fun compactReportMarksOnlyStaleRowsAndExtremeValues() {
        val t = Instant.parse("2026-12-17T19:52:00Z").epochSecond
        val text = formatRsi(listOf(RsiRow("X5", 15.7, t), RsiRow("GAZP", 20.0, t - 1800),
            RsiRow("SBER", 80.0, t), RsiRow("VKCO", 80.1, t - 1860)))
        assertContains(text, "🕒 17.12 · 22:22–22:52 МСК")
        assertContains(text, "🔴 Перепроданность ≤ 30 · 2 акции\nX5 · 15,7\nGAZP · 20,0\n\n")
        assertContains(text, "🟢 Перекупленность ≥ 70 · 2 акции\nVKCO · 80,1 · 17.12 22:21\nSBER · 80,0")
        val payload = OutgoingMessage(text, null, null, null, "2").telegramPayload("1")
        val entities = payload["entities"] as List<*>
        fun spans(type: String) = entities.filterIsInstance<Map<*, *>>().filter { it["type"] == type }.map {
            val start = it["offset"] as Int
            text.substring(start, start + (it["length"] as Int))
        }
        assertEquals(listOf("X5", "GAZP", "VKCO", "SBER"), spans("text_link"))
        assertEquals(listOf("15,7", "80,1"), spans("bold").filter { ',' in it })
    }

    @Test
    fun singleTimeAndEmptyZone() {
        val t = Instant.parse("2026-12-17T19:52:00Z").epochSecond
        val text = formatRsi(List(21) { RsiRow("T$it", 25.0, t) })
        assertContains(text, "🕒 17.12 22:52 МСК")
        assertContains(text, "30 · 21 акция")
        assertContains(text, "70 · 0 акций\nНет акций")
    }
}
