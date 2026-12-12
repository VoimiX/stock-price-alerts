package tickerping

import java.sql.Connection

private const val MAX_TEXT = 3500
private const val PAGE_SIZE = 10
private const val REPLY_HELP = "Выберите отзыв в /inbox и нажмите «Ответить»."
private const val CANCEL = "Отмена — /cancel. На ввод есть 15 минут."

private fun Connection.awaitText(chat: Long, ticket: Long? = null) {
    change("delete from feedback_drafts where expires_at <= now()")
    change("""insert into feedback_drafts(chat_id, ticket_id, expires_at)
        values (?, nullif(?::bigint, 0), now() + interval '15 minutes')
        on conflict(chat_id) do update set ticket_id=excluded.ticket_id, expires_at=excluded.expires_at""",
        chat, ticket ?: 0L)
}

internal fun Connection.feedbackCommand(chat: Long, admin: Long, text: String): String? {
    val parts = text.split(Regex("\\s+"), limit = 2)
    val args = parts.getOrNull(1).orEmpty()
    if (text.startsWith("/")) {
        val cancelled = change("delete from feedback_drafts where chat_id=?", chat) > 0
        return when (parts.first()) {
            "/cancel" -> if (cancelled) "Ввод отменён." else "Нет активного ввода."
            "/feedback" -> submitFeedback(chat, admin, args)
            "/reply" -> if (chat == admin) {
                val fields = args.split(Regex("\\s+"), limit = 2)
                val ticket = fields.first().removePrefix("#").toLongOrNull() ?: return REPLY_HELP
                queueAnswer(admin, ticket, fields.getOrNull(1).orEmpty())
            } else null
            else -> null
        }
    }

    val ticket = rows("""delete from feedback_drafts where chat_id=? and expires_at > now()
        returning coalesce(ticket_id, 0)""", chat) { it.getLong(1) }.singleOrNull() ?: return null
    return when {
        ticket == 0L -> if (chat == admin) null else submitFeedback(chat, admin, text)
        chat == admin -> queueAnswer(admin, ticket, text)
        else -> null
    }
}

private fun Connection.submitFeedback(chat: Long, admin: Long, text: String): String {
    if (text.isBlank() || text.length > MAX_TEXT) {
        awaitText(chat)
        return "Пришлите отзыв одним сообщением до $MAX_TEXT символов. Администратор ответит через бота. $CANCEL"
    }
    val ticket = rows("insert into feedback(chat_id, body) values (?, ?) returning id", chat, text) {
        it.getLong(1)
    }.single()
    enqueueMenu(admin, "Новый отзыв #$ticket\n\n$text", listOf(button("Ответить", "reply:$ticket")))
    return "Спасибо! Отзыв #$ticket отправлен администратору. Ответ придёт в этот чат."
}

private fun button(label: String, data: String) = mapOf("text" to label, "callback_data" to data)

private fun Connection.enqueueMenu(admin: Long, body: String, buttons: List<Map<String, String>>) {
    if (buttons.isEmpty()) {
        change("insert into messages(chat_id, body) values (?, ?)", admin, body)
        return
    }
    val markup = json.writeValueAsString(mapOf("inline_keyboard" to buttons.map { listOf(it) }))
    change("insert into messages(chat_id, body, reply_markup) values (?, ?, ?::jsonb)", admin, body, markup)
}

internal fun Connection.showInbox(admin: Long, args: String) {
    change("delete from feedback_drafts where chat_id=?", admin)
    val buttons = mutableListOf<Map<String, String>>()
    val body = inbox(args, buttons)
    enqueueMenu(admin, body, buttons)
}

private fun Connection.inbox(args: String, buttons: MutableList<Map<String, String>>): String {
    val page = if (args.isBlank()) 1 else args.toIntOrNull()?.takeIf { it > 0 } ?: return "Пример: /inbox 2"
    val count = rows("select count(*) from feedback") { it.getLong(1) }.single()
    if (count == 0L) return "Неотвеченных обращений нет."
    val pages = (count + PAGE_SIZE - 1) / PAGE_SIZE
    if (page > pages) return "Страниц: $pages. Вернуться к началу — /inbox"
    val lines = rows("""select id, to_char(created_at at time zone 'Europe/Moscow', 'DD.MM HH24:MI'),
        left(body, 120), reply_message_id is not null from feedback order by id limit ? offset ?""",
        PAGE_SIZE, (page - 1L) * PAGE_SIZE) {
        val ticket = it.getLong(1)
        if (!it.getBoolean(4)) buttons.add(button("Ответить #$ticket", "reply:$ticket"))
        val status = if (it.getBoolean(4)) " · отправляется" else ""
        val preview = it.getString(3).replace(Regex("\\s+"), " ")
        "#${it.getLong(1)} · ${it.getString(2)} МСК$status\n$preview"
    }
    if (page > 1) buttons.add(button("← Назад", "inbox:${page - 1}"))
    if (page < pages) buttons.add(button("Далее →", "inbox:${page + 1}"))
    return buildString {
        appendLine("Без ответа: $count · стр. $page/$pages")
        append(lines.joinToString("\n\n"))
    }
}

internal fun Connection.handleFeedbackButton(query: com.fasterxml.jackson.databind.JsonNode, admin: Long) {
    val chat = query.path("message").path("chat")
    if (query.path("from").path("id").asLong() != admin ||
        chat.path("type").asText() != "private" || chat.path("id").asLong() != admin) return
    val data = query.path("data").asText()
    val number = data.substringAfter(":").toLongOrNull()?.takeIf { it > 0 } ?: return
    when (data.substringBefore(":")) {
        "inbox" -> showInbox(admin, number.toString())
        "reply" -> {
            change("delete from feedback_drafts where chat_id=?", admin)
            val prompt = queueAnswer(admin, number, "")
            change("insert into messages(chat_id, body) values (?, ?)", admin, prompt)
        }
    }
}

private fun Connection.queueAnswer(admin: Long, ticket: Long, text: String): String {
    val request = rows("select chat_id, body, reply_message_id from feedback where id=? for update", ticket) {
        Triple(it.getLong(1), it.getString(2), it.getObject(3) != null)
    }.singleOrNull() ?: return "Обращение #$ticket не найдено или уже закрыто."
    val (recipient, question, pending) = request
    if (pending) return "Ответ на обращение #$ticket уже отправляется."
    if (text.isBlank() || text.length > MAX_TEXT) {
        awaitText(admin, ticket)
        return "Отзыв #$ticket\n\n$question\n\nПришлите ответ до $MAX_TEXT символов. $CANCEL"
    }
    val messageId = rows("insert into messages(chat_id, body) values (?, ?) returning id",
        recipient, "Ответ администратора на отзыв #$ticket\n\n$text") { it.getLong(1) }.single()
    change("update feedback set reply_message_id=? where id=?", messageId, ticket)
    return "Ответ на обращение #$ticket поставлен в очередь."
}

internal fun Connection.finishAnswer(messageId: Long, delivered: Boolean) {
    val sql = if (delivered) "delete from feedback where reply_message_id=? returning id"
        else "update feedback set reply_message_id=null where reply_message_id=? returning id"
    val ticket = rows(sql, messageId) { it.getLong(1) }.singleOrNull() ?: return
    val result = if (delivered) "Telegram принял ответ на обращение #$ticket."
        else "Ответ на обращение #$ticket не доставлен. Обращение осталось в /inbox."
    change("insert into messages(body) values (?)", result)
}
