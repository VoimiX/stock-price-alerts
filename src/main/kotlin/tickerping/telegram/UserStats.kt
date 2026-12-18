package tickerping.telegram

import com.fasterxml.jackson.databind.JsonNode
import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.telegram.command.isPublicCommand

private fun Connection.appendActivity(id: Long, updateId: Long, time: Long, action: String) {
    change("""insert into user_activity(telegram_id,update_id,event_at,action)
        values (?,nullif(?,-1),to_timestamp(?),?) on conflict(update_id) do nothing""",
        id, updateId, time, action)
}

internal fun Connection.recordActivity(message: JsonNode, text: String, updateId: Long) {
    val sender = message.path("from")
    val time = message.path("date").asLong(Instant.now().epochSecond)
    val name = text.takeWhile { !it.isWhitespace() }
    val command = isPublicCommand(name)
    change("""insert into bot_users(telegram_id, username, first_name, created_at, last_active_at, commands_count)
        values (?, nullif(?, ''), nullif(?, ''), to_timestamp(?), to_timestamp(?), ?)
        on conflict(telegram_id) do update set
            username=excluded.username, first_name=excluded.first_name,
            last_active_at=greatest(bot_users.last_active_at, excluded.last_active_at),
            commands_count=bot_users.commands_count + excluded.commands_count,
            is_blocked=false""",
        sender.path("id").asLong(), sender.path("username").asText(""), sender.path("first_name").asText(""),
        time, time, if (command) 1 else 0)
    // Only store allowlisted command names, never arguments or arbitrary input.
    appendActivity(sender.path("id").asLong(), updateId, time, when {
        command -> name
        text.startsWith("/") -> "unknown"
        else -> "message"
    })
}

internal fun Connection.recordMembership(event: JsonNode, updateId: Long = -1, adminId: Long = 0) {
    val chat = event.path("chat")
    if (chat.path("type").asText() != "private") return
    val blocked = when (event.path("new_chat_member").path("status").asText()) {
        "kicked" -> true
        "member" -> false
        else -> return
    }
    val id = chat.path("id").asLong()
    if (id <= 0 || id == adminId) return
    if (change("update bot_users set is_blocked=? where telegram_id=? and is_blocked<>?", blocked, id, blocked) > 0) {
        appendActivity(id, updateId, event.path("date").asLong(Instant.now().epochSecond),
            if (blocked) "blocked" else "unblocked")
    }
}

internal fun Connection.userStats(now: Instant = Instant.now()): String {
    val zone = ZoneId.of("Europe/Moscow")
    val today = now.atZone(zone).toLocalDate().atStartOfDay(zone).toEpochSecond()
    val week = now.epochSecond - 7 * 86400L
    return rows("""select count(*) as total,
        count(*) filter(where created_at >= to_timestamp(?)) as today,
        count(*) filter(where created_at >= to_timestamp(?)) as week,
        count(*) filter(where last_active_at >= to_timestamp(?)) as dau,
        count(*) filter(where last_active_at >= to_timestamp(?)) as wau,
        count(*) filter(where last_active_at >= to_timestamp(?)) as mau,
        coalesce(sum(commands_count), 0) as commands,
        count(*) filter(where is_blocked) as blocked
        from bot_users""", today, week, now.epochSecond - 86400L, week, now.epochSecond - 30 * 86400L) {
        """👥 Пользователи · без администратора
Всего — ${it.getLong("total")}
Новых сегодня (МСК) — ${it.getLong("today")}
Новых за 7 суток — ${it.getLong("week")}

📊 Активность
24 часа (DAU) — ${it.getLong("dau")}
7 суток (WAU) — ${it.getLong("wau")}
30 суток (MAU) — ${it.getLong("mau")}

💬 Команд — ${it.getLong("commands")}
Заблокировали бота — ${it.getLong("blocked")}"""
    }.single()
}
