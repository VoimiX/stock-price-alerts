package tickerping

import kotlin.test.*
import tickerping.http.ApiFailure
import tickerping.http.json
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.save
import tickerping.persistence.stockId
import tickerping.persistence.transaction
import tickerping.ranking.TopPeriod
import tickerping.telegram.handleMessage

class TelegramAccessTest : PostgresTest() {
    private val admin = 5000000001L
    private val guest = 6000000002L

    private fun receive(text: String, id: Long = guest, sender: Long = id, type: String = "private") {
        val message = json.readTree("""{"chat":{"id":$id,"type":"$type"},"from":{"id":$sender},"text":"$text"}""")
        transaction { handleMessage(message, admin) }
    }

    @Test
    fun rankingsSendGainersThenLosersAfterBackgroundRefresh() {
        val now = java.time.Instant.now().epochSecond
        for ((ticker, price) in listOf("MOEX:SBER" to "105", "MOEX:GAZP" to "97")) {
            watch(ticker)
            transaction {
                save(stockId(ticker), listOf(
                    tickerping.market.Quote(now - 31 * 86400, 100.toBigDecimal()),
                    tickerping.market.Quote(now - 60, price.toBigDecimal())
                ))
            }
        }
        try {
            tickerping.ranking.topCache.invalidate()
            tickerping.ranking.topCache.refreshDue()
            for (period in TopPeriod.entries - TopPeriod.SESSION) {
                for (chat in listOf(guest, admin)) {
                    receive(period.command, chat)
                    assertEquals(listOf("top", "top"), transaction {
                        rows("select reply_type from messages order by id") { it.getString(1) }
                    })
                    assertEquals("🟩 Топ-5 по росту за ${period.label}:\nSBER  +5,00%", next(chat))
                    assertEquals("🟥 Топ-5 по падению за ${period.label}:\nGAZP  -3,00%", next(chat))
                }
            }
        } finally {
            tickerping.ranking.topCache.invalidate()
        }
    }

    private fun next(expected: Long): String {
        var result: String? = null
        deliverNext {
            val payload = it.telegramPayload(admin.toString())
            assertEquals(expected.toString(), payload["chat_id"])
            result = payload["text"] as String
        }
        return assertNotNull(result)
    }

    @Test
    fun welcomeShowsRankingsOnFirstTextAndExplicitStartOnly() {
        receive("Привет")
        val welcome = next(guest)
        assertContains(welcome, "нажми /top ")
        assertContains(welcome, "2% за последние 24 часа")
        assertContains(welcome, "/top_session")
        assertContains(welcome, "/top_week")
        assertContains(welcome, "/top_month")
        receive("Спасибо")
        assertTrue(messages().isEmpty())
        receive("/start referral")
        assertEquals(welcome, next(guest))
        assertTrue(messages().isEmpty())
    }

    @Test
    fun welcomeExamplesFollowCurrentWatchList() {
        tickerping.market.syncStockLists()
        receive("/start")
        val welcome = next(guest)
        assertContains(welcome, "ликвидные акции из первого котировального списка Мосбиржи")
        assertContains(welcome, "Сбербанк (SBER), Газпром (GAZP), Лукойл (LKOH), Яндекс (YDEX)")
        assertEquals(1, welcome.split("/list").size - 1)
        transaction { change("delete from watches where symbol=?", symbol) }
        receive("/start")
        assertFalse("(SBER)" in next(guest))
    }

    @Test
    fun watchListExplainsDailyAndCustomRules() {
        receive("/list")
        assertEquals("Список пуст.", next(guest))
        watch()
        watch("MOEX:GAZP")
        receive("/list")
        val daily = next(guest)
        assertEquals(
            "🔔 Уведомляю о росте или падении акций более чем на 2% за последние 24 часа.\n\n" +
                "Следующее уведомление — при изменении цены ещё более чем на 2%.\n\n" +
                "MOEX: GAZP, SBER",
            daily
        )
        receive("/watch MOEX:SBER 7d 4,5", admin)
        next(admin)
        receive("/list")
        val mixed = next(guest)
        assertContains(mixed, "2% за последние 24 часа")
        assertContains(mixed, "4,5% за последние 7 дней")
        assertContains(mixed, "Следующее уведомление — при изменении цены ещё более чем на 4,5%.")
    }

    @Test
    fun publicCommandsReplyOnlyToCaller() {
        watch()
        for (command in listOf("/start", "/help", "/list", "/status", "/top", "/top_week", "/top_month")) {
            receive(command)
            val text = next(guest)
            when (command) {
                "/start" -> {
                    assertContains(text, "Привет! Я TickerPing")
                    assertContains(text, "/feedback")
                    assertContains(text, "/help")
                }
                "/help" -> assertContains(text, "/top_week")
                "/list" -> assertContains(text, "SBER")
                "/status" -> assertContains(text, "Котировки")
                else -> assertContains(text, TopPeriod.entries.single { it.command == command }.label)
            }
            assertFalse(listOf("/watch", "/remove", "/health", "/errors").any { it in text })
        }
    }

    @Test
    fun directAdminCommandsAreDeniedBeforeExecution() {
        watch()
        receive("/help")
        val help = next(guest)
        for (text in listOf("/errors", "/health", "/watch MOEX:GAZP", "/remove MOEX:SBER 24h")) {
            receive(text)
            assertEquals(help, next(guest))
        }
        assertEquals(listOf(symbol), transaction { rows("select symbol from watches") { it.getString(1) } })
        assertTrue(transaction { rows("select symbol from muted") { it.getString(1) }.isEmpty() })
    }

    @Test
    fun chatTypeAndSenderAreChecked() {
        receive("/health", id = admin, sender = guest)
        receive("/help", id = guest, sender = admin)
        receive("/list", id = admin, type = "group")
        receive("/list", id = -12, sender = admin, type = "supergroup")
        assertTrue(messages().isEmpty())
    }

    @Test
    fun commandsStayPrivateAndPriceAlertsReachBothChats() {
        receive("/watch MOEX:SBER", admin)
        receive("/list")
        ingest(quote(0, "100"), quote(10, "103"))
        receive("/help", admin)
        receive("/remove MOEX:SBER 24h", admin)
        assertContains(next(admin), "Правило сохранено")
        assertContains(next(guest), "SBER")
        assertContains(next(admin), "↑ 3,00%")
        assertContains(next(guest), "↑ 3,00%")
        assertContains(next(admin), "/errors")
        assertContains(next(admin), "Правило удалено")
    }

    @Test
    fun eachActiveChatReceivesOneSignalAndRetriesAreIndependent() {
        watch()
        for (chat in guest..guest + 2) {
            receive("/start", chat)
            next(chat)
        }
        transaction { change("update bot_users set is_blocked=true where telegram_id=?", guest + 2) }
        ingest(quote(0, "100"), quote(10, "103"))
        val alert = next(admin)
        deliverNext {
            assertEquals(guest.toString(), it.chatId)
            throw java.io.IOException("Temporary failure")
        }
        assertEquals(alert, next(guest + 1))
        transaction { change("update message_delivery set next_attempt_at=now()") }
        assertEquals(alert, next(guest))
        assertTrue(messages().isEmpty())
    }

    @Test
    fun retriesKeepTheRecipientAndBlockedChatsDoNotStopDelivery() {
        receive("/help")
        deliverNext { throw ApiFailure(429, 5) }
        transaction { change("update message_delivery set next_attempt_at=now()") }
        next(guest)
        receive("/help")
        receive("/help", admin)
        deliverNext { throw ApiFailure(403, null) }
        assertContains(next(admin), "/health")
        transaction {
            assertEquals(1, rows("select count(*) from message_delivery where next_attempt_at is null") {
                it.getInt(1)
            }.single())
        }
    }
}
