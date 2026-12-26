package tickerping.telegram.command

import java.sql.Connection
import tickerping.config.defaultDailyThreshold
import tickerping.health.healthReport
import tickerping.logging.errorLog
import tickerping.market.Market
import tickerping.monitoring.quoteStatus
import tickerping.persistence.rows
import tickerping.ranking.TopPeriod
import tickerping.ranking.enqueueMap
import tickerping.ranking.enqueueRollingMap
import tickerping.ranking.topCache
import tickerping.ranking.rsiReport
import tickerping.telegram.acceptDraft
import tickerping.telegram.cancelDraft
import tickerping.telegram.formatHealth
import tickerping.telegram.replyToFeedback
import tickerping.telegram.showInbox
import tickerping.telegram.submitFeedback
import tickerping.telegram.userStats

private fun Connection.marketIntro(): String {
    if (Market.enabled != setOf(Market.MOEX)) return "Слежу за акциями и показываю лидеров роста и падения."
    val examples = rows("""select s.name, s.symbol from stocks s
        where s.market=? and s.name is not null
        and exists (select 1 from watches w where w.symbol=s.market || ':' || s.symbol)
        order by array_position(array['SBER','GAZP','LKOH','YDEX'], s.symbol), s.symbol limit 4""",
        Market.MOEX.name) { "${it.getString(1)} (${it.getString(2)})" }
    return buildString {
        append("Основу списка составляют ликвидные акции из первого котировального списка Мосбиржи. В него также входят отдельные бумаги второго уровня.")
        if (examples.isNotEmpty()) append("\n\nСреди них — ${examples.joinToString(", ")}.")
        append("\nВесь список — /list.")
    }
}

internal fun Connection.welcome(isAdmin: Boolean): String {
    val feedback = if (isAdmin) "Отзывы пользователей — /inbox. Выбрать отзыв и ответить — /reply."
        else "Есть вопрос или идея? Напиши через /feedback. Ответ придёт сюда."
    return """Привет! Я TickerPing 👋
${marketIntro()}

🔔 Когда цена вырастет или упадёт больше чем на заданный порог, я пришлю уведомление сюда. По умолчанию порог — $defaultDailyThreshold% за последние 24 часа.

📈 Пока ждёшь первый сигнал, нажми /top и посмотри топ-5 по росту и падению за последние 24 часа.

/top_session — за основную сессию Мосбиржи
/map — тепловая карта акций за основную сессию
/map_week — тепловая карта акций за 7 дней
/map_month — тепловая карта акций за 30 дней
/top_week — за 7 дней
/top_month — за 30 дней

В рейтинги попадают акции с изменением цены от 1%. Нажми на тикер, чтобы открыть график.

/rsi — акции Мосбиржи с RSI(14) до 30 или от 70. Сообщу о входе в зону и выходе из неё.

🕒 /status — когда обновились котировки

💬 $feedback

/help — все доступные команды"""
}

internal enum class Access { PUBLIC, ADMIN, USER }

internal class CommandContext(
    val chat: Long,
    val admin: Long,
    val text: String,
    val watchChanged: () -> Unit = {}
) {
    val isAdmin = chat == admin
    val name = text.takeWhile { !it.isWhitespace() }
    val args = text.drop(name.length).trim()
}

internal class BotCommand(
    val name: String,
    val description: String,
    val access: Access = Access.PUBLIC,
    val execute: Connection.(CommandContext) -> List<String>
) {
    fun allowed(admin: Boolean) = when (access) {
        Access.PUBLIC -> true
        Access.ADMIN -> admin
        Access.USER -> !admin
    }
}

private fun singleReply(
    name: String,
    description: String,
    access: Access = Access.PUBLIC,
    execute: Connection.(CommandContext) -> String?
) = BotCommand(name, description, access) { ctx -> listOfNotNull(execute(ctx)) }

private val commands = buildList {
    add(singleReply("/health", "Состояние сервиса", Access.ADMIN) { formatHealth(healthReport()) })
    for (period in TopPeriod.entries) {
        add(BotCommand(period.command, "Топ-5 за ${period.label}") {
            topCache.get(period)
        })
    }
    add(singleReply("/map", "Тепловая карта акций за основную сессию") { enqueueMap(it.chat) })
    for (period in listOf(TopPeriod.WEEK, TopPeriod.MONTH)) {
        add(singleReply("/map_${period.name.lowercase()}", "Тепловая карта акций за ${period.label}") {
            enqueueRollingMap(it.chat, period)
        })
    }
    add(singleReply("/rsi", "Перекупленность и перепроданность") { rsiReport() })
    add(singleReply("/list", "Список акций и пороги") { watchList() })
    add(singleReply("/status", "Статус котировок") { quoteStatus() })
    add(singleReply("/feedback", "Написать отзыв", Access.USER) { submitFeedback(it.chat, it.admin, it.args) })
    add(singleReply("/help", "Список команд") { helpText(it.isAdmin) })
    add(singleReply("/start", "Начать работу") { welcome(it.isAdmin) })
    add(singleReply("/inbox", "Неотвеченные обращения", Access.ADMIN) {
        showInbox(it.admin, it.args)
        null
    })
    add(singleReply("/reply", "Ответить на отзыв", Access.ADMIN) {
        if (it.args.isEmpty()) {
            showInbox(it.admin, "")
            null
        } else replyToFeedback(it.admin, it.args)
    })
    add(singleReply("/user_stats", "Статистика пользователей", Access.ADMIN) { userStats() })
    add(singleReply("/errors", "Последние 10 предупреждений и ошибок", Access.ADMIN) { errorLog.report() })
    add(singleReply("/watch", "Добавить правило", Access.ADMIN) { editWatch(it.text, false, it.watchChanged) })
    add(singleReply("/remove", "Удалить правило", Access.ADMIN) { editWatch(it.text, true, it.watchChanged) })
    add(singleReply("/cancel", "Отменить ввод") {
        if (cancelDraft(it.chat)) "Ввод отменён." else "Нет активного ввода."
    })
}.associateBy { it.name }

internal fun isPublicCommand(name: String) = commands[name]?.allowed(false) == true

internal fun menu(admin: Boolean) = commands.values.filter { it.allowed(admin) && it.name != "/cancel" }

private fun helpText(admin: Boolean): String = buildString {
    appendLine("TickerPing · Мониторинг акций")
    append(menu(admin).joinToString("\n") { "${it.name} — ${it.description}" })
    append("\n\n/top_session показывает изменение цены с открытия основной сессии Мосбиржи (09:00–19:00 МСК). В рейтинг попадают акции с изменением от 1%.")
    append("\n⚠️ Вне основной сессии бот показывает итоги последней завершённой сессии.")
    append("\n\n/map — площадь плитки показывает оборот в рублях за основную сессию, цвет — изменение цены относительно закрытия предыдущей основной сессии. Зелёный — рост, красный — падение.\n/map_week и /map_month — оборот и изменение цены за последние 7 и 30 дней по всем сессиям Мосбиржи. Обновляются каждые ${tickerping.ranking.ROLLING_MAP_MINUTES} минут.")
    if (admin) append("\n\n/watch US:NVDA — ±$defaultDailyThreshold% за 24 часа\n/watch MOEX:SBER 7d 5\n/remove US:NVDA 24h")
}

internal fun Connection.dispatch(ctx: CommandContext): List<String> {
    if (!ctx.text.startsWith("/")) return listOfNotNull(acceptDraft(ctx.chat, ctx.admin, ctx.text))
    val command = commands[ctx.name]
    if (ctx.isAdmin && commands[ctx.name.substringBefore('@')]?.access == Access.USER) return emptyList()
    if (ctx.name != "/cancel") cancelDraft(ctx.chat)
    if (command == null || !command.allowed(ctx.isAdmin)) return listOf(helpText(ctx.isAdmin))
    return command.execute(this, ctx)
}
