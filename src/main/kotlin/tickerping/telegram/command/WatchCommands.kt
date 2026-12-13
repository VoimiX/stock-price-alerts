package tickerping.telegram.command

import java.sql.Connection
import tickerping.alert.MIN_INTERVAL_SECONDS
import tickerping.config.defaultDailyThreshold
import tickerping.market.Market
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.ranking.topCache

private data class ListedWatch(val symbol: String, val days: Int, val threshold: String) {
    val period get() = if (days == 1) "24 часа" else "$days дней"
    val percent get() = threshold.replace('.', ',') + "%"
}

internal fun Connection.watchList(): String {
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
    if (rules.isEmpty()) return "Список пуст."
    val groups = rules.groupBy { it.days to it.threshold }
    val explanation = "Между котировками должно пройти не меньше ${MIN_INTERVAL_SECONDS / 60} минут. " +
        "Пока последний сигнал по акции попадает в указанный период, считаю изменение от цены в этом сигнале."
    return groups.values.joinToString("\n\n") { group ->
        val rule = group.first()
        val title = if (groups.size == 1)
            "🔔 Пришлю уведомление, если за последние ${rule.period} цена акции вырастет или упадёт больше чем на ${rule.percent}."
        else "🔔 Рост или падение больше чем на ${rule.percent} за последние ${rule.period}"
        val tickers = group.groupBy { it.symbol.substringBefore(':') }
            .entries.joinToString("\n") { (market, watches) ->
                "$market: " + watches.joinToString(", ") { it.symbol.substringAfter(':') }
            }
        "$title\n\n$tickers"
    } + "\n\n$explanation"
}

internal fun Connection.editWatch(input: String, remove: Boolean): String {
    val words = input.split(Regex("\\s+"))
    val help = if (remove) "/remove US:NVDA 24h" else
        "/watch MOEX:SBER 24h $defaultDailyThreshold\n/watch MOEX:SBER 7d 5\nПорог задаётся в процентах для роста и падения."
    val symbol = words.getOrNull(1)?.uppercase() ?: return help
    val market = Market.fromSymbol(symbol) ?: return help
    if (market !in Market.enabled) return "Мониторинг $market выключен."
    val days = when (words.getOrNull(2)) {
        "24h", "day", null -> 1
        "7d", "week" -> 7
        else -> return help
    }
    if (remove) {
        if (words.size != 3) return help
        if (days == 1) change("insert into muted values (?) on conflict do nothing", symbol)
        val count = change("delete from watches where symbol=? and days=?",symbol,days)
        if (count > 0) topCache.invalidate()
        return if (count > 0) "Правило удалено." else "Такого правила нет."
    }
    if (words.size !in 2..4 || (days == 7 && words.size != 4)) return help
    val value = words.getOrNull(3)?.replace(',', '.') ?: defaultDailyThreshold
    if (!Regex("[0-9]{1,6}(\\.[0-9]{1,4})?").matches(value)) return "Введите положительный процент."
    val threshold = value.toBigDecimal()
    if (threshold.signum() <= 0) return "Процент должен быть больше нуля."
    if (days == 1) change("delete from muted where symbol=?", symbol)
    change("""insert into watches(symbol,days,threshold) values (?,?,?) on conflict(symbol,days)
        do update set threshold=excluded.threshold, automatic=false""",
        symbol,days,threshold)
    topCache.invalidate()
    return "Правило сохранено: $symbol, ${days} сут., ±$threshold%. Ожидаю данные."
}
