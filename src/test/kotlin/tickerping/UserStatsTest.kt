package tickerping

import java.time.Instant
import kotlin.test.*
import tickerping.http.json
import tickerping.persistence.initialize
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.telegram.routeUpdate
import tickerping.telegram.handleMessage
import tickerping.telegram.recordMembership
import tickerping.telegram.userStats

class UserStatsTest : PostgresTest() {
    private val admin = 5000000000L
    private val guest = admin + 1
    private val now = Instant.parse("2026-12-11T21:30:00Z")

    private fun send(id: Long, text: String, ago: Long = 0, name: String = "Alex", type: String = "private") {
        val message = json.readTree("""{"chat":{"id":$id,"type":"$type"},"date":${now.epochSecond - ago},
            "from":{"id":$id,"first_name":"$name","username":"user$id"},"text":"$text"}""")
        transaction { handleMessage(message, admin) }
    }

    @Test
    fun activityDistinguishesSimultaneousUsersAndRetries() {
        fun submit(update: Long, id: Long, text: String) {
            val event = json.readTree("""{"update_id":$update,"message":{"chat":{"type":"private","id":$id},
                "from":{"id":$id},"date":12345,"text":"$text"}}""")
            assertTrue(routeUpdate(event, admin, System.currentTimeMillis() + 10000))
        }
        submit(1, guest, "/help secret")
        submit(1, guest, "/help secret")
        submit(2, guest + 1, "private text")
        submit(3, guest, "/secret")
        submit(4, admin, "/help")
        send(guest, "/help", type = "group")
        val activity = transaction {
            rows("select telegram_id,update_id,action,extract(epoch from event_at) from user_activity order by id") {
                listOf(it.getLong(1), it.getLong(2), it.getString(3), it.getLong(4))
            }
        }
        assertEquals(listOf(listOf(guest, 1L, "/help", 12345L), listOf(guest + 1, 2L, "message", 12345L),
            listOf(guest, 3L, "unknown", 12345L)), activity)
    }

    private fun report() = transaction { userStats(now) }

    @Test
    fun repeatedMessagesUpdateOneProfileAndSurviveInitialization() {
        send(guest, "/start", 3600)
        send(guest, "/feedback", 60)
        send(guest, "Привет", name = "Sam")
        initialize()
        val stats = report()
        assertContains(stats, "Всего — 1")
        assertContains(stats, "Новых сегодня (МСК) — 0")
        assertContains(stats, "Команд — 2")
        assertEquals("Sam", transaction { rows("select first_name from bot_users") { it.getString(1) }.single() })
    }

    @Test
    fun windowsCountUniqueAccountsAcrossMoscowMidnight() {
        val day = 86400L
        listOf(0L, 1800L, 1801L, day, 7*day, 30*day, 31*day).forEachIndexed { index, ago ->
            send(guest + index, "/help", ago)
        }
        send(guest + 6, "/help")
        val stats = report()
        assertContains(stats, "Всего — 7")
        assertContains(stats, "Новых сегодня (МСК) — 2")
        assertContains(stats, "Новых за 7 суток — 5")
        assertContains(stats, "(DAU) — 5")
        assertContains(stats, "(WAU) — 6")
        assertContains(stats, "(MAU) — 7")
    }

    @Test
    fun onlyAdminGetsStatsAndGroupChatsAreIgnored() {
        send(admin, "/user_stats")
        assertContains(messages().single(), "Всего — 0")
        send(guest, "/user_stats")
        assertFalse(messages().last().contains("Всего"))
        assertFalse(messages().last().contains("/user_stats"))
        send(guest + 1, "/help", type = "group")
        assertContains(report(), "Всего — 1")
        assertContains(report(), "Команд — 0")
    }

    @Test
    fun membershipUpdatesDoNotCreateUsersOrChangeActivity() {
        fun membership(status: String) = transaction {
            recordMembership(json.readTree("""{"chat":{"type":"private","id":$guest},
                "new_chat_member":{"status":"$status"}}"""))
        }
        membership("kicked")
        assertContains(report(), "Всего — 0")
        send(guest, "/start", 90000)
        membership("kicked")
        assertContains(report(), "Заблокировали бота — 1")
        membership("member")
        assertContains(report(), "Заблокировали бота — 0")
        assertContains(report(), "(DAU) — 0")
        assertEquals(listOf("/start", "blocked", "unblocked"), transaction {
            rows("select action from user_activity order by id") { it.getString(1) }
        })
        membership("kicked")
        send(guest, "/help")
        assertContains(report(), "Заблокировали бота — 0")
    }
}
