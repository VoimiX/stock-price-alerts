package tickerping

internal const val defaultDailyThreshold = "2"
private fun welcome(isAdmin: Boolean): String {
    val market = if (Market.enabled == setOf(Market.MOEX)) "акциями Московской биржи" else "акциями"
    val feedback = if (isAdmin) "Отзывы пользователей — /inbox. Выбрать отзыв и ответить — /reply."
        else "Есть вопрос или идея? Напиши через /feedback. Ответ придёт сюда."
    return """Привет! Я TickerPing 🤑
Помогаю следить за $market.

📈 Кто вырос и кто упал за сутки? Посмотри /top.
За неделю — /top_week, за месяц — /top_month.

🎰 Какие акции я отслеживаю? Открой /list.
В /status можно проверить, когда обновились котировки.

💬 $feedback

/help — все доступные команды"""
}

private const val publicHelp = """TickerPing · Мониторинг акций
/list — отслеживаемые акции и пороги
/status — состояние котировок
/top — лидеры роста и падения за 24 часа
/top_week — за 7 дней
/top_month — за 30 дней
/feedback — написать отзыв
/help — список команд"""

private const val help = """/watch US:NVDA — ±$defaultDailyThreshold% за 24 часа
/watch MOEX:SBER 7d 5
/list
/status
/user_stats — статистика пользователей
/health — состояние сервиса, CPU, память и кэш
/errors — последние 10 предупреждений и ошибок
/inbox — неотвеченные обращения
/reply — выбрать отзыв и ответить
/top — лидеры роста и падения за 24 часа
/top_week — за 7 дней
/top_month — за 30 дней
/remove US:NVDA 24h
Порог задаётся в процентах для роста и падения."""

private data class ListedWatch(val symbol: String, val days: Int, val threshold: String) {
    val settings get() = "$days сут. · ±${threshold.replace('.', ',')}%"
}

private fun java.sql.Connection.watchList(): String {
    val markets = createArrayOf("text", Market.enabled.map { it.name }.toTypedArray())
    val rules = try {
        rows("""select symbol, days, threshold from watches
            where split_part(symbol, ':', 1) = any(?) order by symbol, days""", markets) {
            ListedWatch(it.getString(1), it.getInt(2), it.getBigDecimal(3).stripTrailingZeros().toPlainString())
        }
    } finally {
        markets.free()
    }
    return formatWatchList(rules)
}

private fun formatWatchList(rules: List<ListedWatch>): String {
    val first = rules.firstOrNull() ?: return "Список пуст."
    if (rules.any { it.days != first.days || it.threshold != first.threshold }) {
        return rules.joinToString("\n") { "${it.symbol} · ${it.settings}" }
    }
    val tickers = rules.groupBy { it.symbol.substringBefore(':') }
        .entries.joinToString("\n") { (market, watches) ->
            "$market: " + watches.joinToString(", ") { it.symbol.substringAfter(':') }
        }
    return "${first.settings}\n$tickers"
}

internal fun java.sql.Connection.command(input: String, isAdmin: Boolean): String {
    val words = input.trim().split(Regex("\\s+"))
    TopPeriod.entries.firstOrNull { it.command == words.first() }?.let { period ->
        return topCache.get(period) { topMovers(it) }.ifBlank { "За ${period.label} нет данных о движениях от 1%." }
    }
    if (words.first() == "/status") return quoteStatus()
    if (words.first() == "/list") return watchList()
    if (words.first() == "/start") return welcome(isAdmin)
    if (!isAdmin) return publicHelp
    if (words.first() == "/user_stats") return userStats()
    if (words.first() == "/errors") return errorLog.report()
    if (words.first() == "/health") return formatHealth(healthReport())
    val symbol = words.getOrNull(1)?.uppercase() ?: return help
    val market = Market.fromSymbol(symbol) ?: return help
    if (market !in Market.enabled) return "Мониторинг $market выключен."
    val days = when (words.getOrNull(2)) {
        "24h", "day", null -> 1
        "7d", "week" -> 7
        else -> return help
    }
    if (words.first() == "/remove" && words.size == 3) {
        if (days == 1) change("insert into muted values (?) on conflict do nothing", symbol)
        val count = change("delete from watches where symbol=? and days=?",symbol,days)
        if (count > 0) topCache.invalidate()
        return if (count > 0) "Правило удалено." else "Такого правила нет."
    }
    if (words.first() != "/watch" || words.size !in 2..4 || (days == 7 && words.size != 4)) return help
    val value = words.getOrNull(3)?.replace(',', '.') ?: defaultDailyThreshold
    if (!Regex("[0-9]{1,6}(\\.[0-9]{1,4})?").matches(value)) return "Введите положительный процент."
    val threshold = value.toBigDecimal()
    if (threshold.signum() <= 0) return "Процент должен быть больше нуля."
    if (market == Market.US && listOf("ALPACA_KEY","ALPACA_SECRET").any { System.getenv(it).isNullOrBlank() })
        return "Для акций США задайте ключи Alpaca на сервере."
    if (days == 1) change("delete from muted where symbol=?", symbol)
    change("""insert into watches(symbol,days,threshold) values (?,?,?) on conflict(symbol,days)
        do update set threshold=excluded.threshold, automatic=false""",
        symbol,days,threshold)
    topCache.invalidate()
    return "Правило сохранено: $symbol, ${days} сут., ±$threshold%. Ожидаю данные."
}

internal fun java.sql.Connection.handleMessage(message: com.fasterxml.jackson.databind.JsonNode, adminId: Long) {
    val chat = message.path("chat")
    val id = chat.path("id").asLong()
    if (chat.path("type").asText() != "private" || id <= 0 || message.path("from").path("id").asLong() != id) return
    val text = message.path("text").textValue()?.trim() ?: return
    if (text.isEmpty() || message.path("from").path("is_bot").asBoolean()) return
    if (id != adminId) recordActivity(message, text)
    if (id == adminId) {
        val name = text.takeWhile { !it.isWhitespace() }
        if (name.substringBefore('@') == "/feedback") return
        if (text == "/reply" || name == "/inbox") return showInbox(adminId, text.drop(name.length).trim())
    }
    val reply = feedbackCommand(id, adminId, text)
        ?: if (text.startsWith("/")) command(text, isAdmin = id == adminId) else return
    reply.chunked(4000).forEach {
        change("insert into messages(body, chat_id) values (?, ?)", it, id)
    }
}

fun startTelegram() {
    val token = System.getenv("TELEGRAM_TOKEN").orEmpty()
    val chat = System.getenv("TELEGRAM_CHAT_ID").orEmpty()
    if (token.isBlank() && chat.isBlank()) return
    val adminId = chat.toLongOrNull()
    require(token.isNotBlank() && adminId != null && adminId > 0) { "Задайте TELEGRAM_TOKEN и TELEGRAM_CHAT_ID" }
    val api = "https://api.telegram.org/bot$token/"
    loop("telegram", 200) {
        val offset = transaction { rows("select next_id from bot_cursor where id=1") { it.getLong(1) }.firstOrNull() ?: 0L }
        val updates = request(api+"getUpdates", body=mapOf("offset" to offset, "timeout" to 25,
            "allowed_updates" to listOf("message", "callback_query", "my_chat_member")))
        for (update in updates.required("result")) {
            val callback = update.get("callback_query")
            transaction {
                if (callback != null) handleFeedbackButton(callback, adminId)
                else if (update.has("my_chat_member")) recordMembership(update.path("my_chat_member"))
                else handleMessage(update.path("message"), adminId)
                change("insert into bot_cursor values(1,?) on conflict(id) do update set next_id=excluded.next_id",
                    update["update_id"].asLong()+1)
            }
            if (callback != null) try {
                request(api+"answerCallbackQuery", body=mapOf("callback_query_id" to callback.path("id").asText()))
            } catch (e: java.io.IOException) {
                log.warn("Не удалось подтвердить нажатие кнопки Telegram", e)
            }
        }
    }
    loop("delivery", 500) {
        deliverNext { message ->
            val response = request(api + "sendMessage", body = message.telegramPayload(chat))
            if (!response.path("ok").asBoolean()) throw ApiFailure.from(response, 502)
        }
    }
}
