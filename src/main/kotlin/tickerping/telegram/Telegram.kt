package tickerping.telegram

import com.fasterxml.jackson.databind.JsonNode
import tickerping.config.TelegramConfig
import tickerping.http.ApiFailure
import tickerping.http.request
import tickerping.logging.log
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.ranking.TopPeriod
import tickerping.scheduler.jobs
import tickerping.scheduler.loop
import tickerping.telegram.command.CommandContext
import tickerping.telegram.command.dispatch
import tickerping.telegram.command.menu
import tickerping.telegram.command.welcome

internal fun java.sql.Connection.handleMessage(message: JsonNode, adminId: Long, updateId: Long = -1, watchChanged: () -> Unit = {}) {
    val chat = message.path("chat")
    val id = chat.path("id").asLong()
    if (chat.path("type").asText() != "private" || id <= 0 || message.path("from").path("id").asLong() != id) return
    val text = message.path("text").textValue()?.trim() ?: return
    if (text.isEmpty() || message.path("from").path("is_bot").asBoolean()) return
    val firstText = id != adminId && !text.startsWith("/") &&
        rows("select 1 from bot_users where telegram_id=?", id) { true }.isEmpty()
    if (id != adminId) recordActivity(message, text, updateId)
    val context = CommandContext(id, adminId, text, watchChanged)
    val replies = dispatch(context).ifEmpty {
        if (firstText) listOf(welcome(isAdmin = false)) else return
    }
    val type = if (TopPeriod.entries.any { it.command == context.name }) "top" else "other"
    for (reply in replies) {
        reply.chunked(4000).forEach {
            change("insert into messages(body, chat_id, reply_type) values (?, ?, ?)", it, id, type)
        }
    }
}

internal fun routeUpdate(update: JsonNode, adminId: Long, deadlineMs: Long? = null): Boolean {
    var changed = false
    val updateId = update.required("update_id").longValue()
    val accepted = processUpdate(update, deadlineMs) {
        changed = false
        when {
            update.has("callback_query") -> handleFeedbackButton(update.path("callback_query"), adminId)
            update.has("my_chat_member") -> recordMembership(update.path("my_chat_member"), updateId, adminId)
            else -> handleMessage(update.path("message"), adminId, updateId) { changed = true }
        }
    }

    // Publish invalidation only after the rule change has committed.
    if (accepted && changed) tickerping.ranking.topCache.invalidate()
    return accepted
}

internal fun startTelegram(config: TelegramConfig) {
    val adminId = config.adminId
    val chat = adminId.toString()
    val api = "https://api.telegram.org/bot${config.token}/"
    jobs.launch("telegram-menu") {
        for (admin in listOf(true, false)) {
            if (jobs.stopping) break
            val scope = if (admin) mapOf("type" to "chat", "chat_id" to chat)
                else mapOf("type" to "all_private_chats")
            val items = menu(admin).map { mapOf("command" to it.name.drop(1), "description" to it.description) }
            try {
                request(api + "setMyCommands", body = mapOf("scope" to scope, "commands" to items))
            } catch (e: java.io.IOException) {
                log.warn("Не удалось обновить меню Telegram", e)
            }
        }
    }
    if (config.gatewaySecret == null) loop("telegram", 200) {
        val offset = transaction { rows("select next_id from bot_cursor where id=1") { it.getLong(1) }.firstOrNull() ?: 0L }
        val updates = jobs.poll {
            request(api + "getUpdates", body = mapOf("offset" to offset, "timeout" to 25,
                "allowed_updates" to listOf("message", "callback_query", "my_chat_member")))
        }
        for (update in updates.required("result")) {
            if (jobs.stopping) break
            val callback = update.get("callback_query")
            routeUpdate(update, adminId)
            if (callback != null) try {
                request(api+"answerCallbackQuery", body=mapOf("callback_query_id" to callback.path("id").asText()))
            } catch (e: java.io.IOException) {
                log.warn("Не удалось подтвердить нажатие кнопки Telegram", e)
            }
        }
    }
    loop("delivery", 500) {
        deliverNext { message ->
            val response = if (message.photo != null)
                tickerping.http.sendPhoto(api + "sendPhoto", message.chatId ?: chat, message.body, message.photo)
            else request(api + "sendMessage", body = message.telegramPayload(chat))
            if (!response.path("ok").asBoolean()) throw ApiFailure.from(response, 502)
        }
    }
}
