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
        assertContains(text, "SBER · RSI")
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
}
