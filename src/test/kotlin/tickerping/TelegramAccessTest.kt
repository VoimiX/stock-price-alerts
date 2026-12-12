package tickerping

import kotlin.test.*
import tickerping.http.ApiFailure
import tickerping.http.json
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.rows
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
    fun adminCommandsAndAutomaticAlertsStayPrivate() {
        receive("/watch MOEX:SBER", admin)
        receive("/list")
        ingest(quote(0, "100"), quote(10, "103"))
        receive("/help", admin)
        receive("/remove MOEX:SBER 24h", admin)
        assertContains(next(admin), "Правило сохранено")
        assertContains(next(guest), "SBER")
        assertContains(next(admin), "↑ 3,00%")
        assertContains(next(admin), "/errors")
        assertContains(next(admin), "Правило удалено")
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
