package tickerping.notification

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tickerping.config.appConfig
import tickerping.market.Market
import tickerping.market.Quote
import tickerping.persistence.change

private val moscowZone = ZoneId.of("Europe/Moscow")
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val dateTimeFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

internal fun Connection.enqueueMovement(stockId: Int, symbol: String, current: Quote, reference: Quote) {
    val delta = current.price - reference.price
    val pct = (delta.abs() * BigDecimal(100)).divide(reference.price, 2, RoundingMode.HALF_UP)
    val arrow = if (delta.signum() > 0) "↑" else "↓"
    val currency = when (Market.fromSymbol(symbol)) {
        Market.MOEX -> " ₽"
        Market.US -> " USD"
        null -> ""
    }
    val start = Instant.ofEpochSecond(reference.end).atZone(moscowZone)
    val end = Instant.ofEpochSecond(current.end).atZone(moscowZone)
    val timeFormat = if (start.toLocalDate() == end.toLocalDate()) clockFormat else dateTimeFormat
    val minutes = (current.end - reference.end) / 60
    val duration = buildList {
        if (minutes >= 1440) add("${minutes / 1440} д")
        if (minutes / 60 % 24 > 0) add("${minutes / 60 % 24} ч")
        if (minutes % 60 > 0) add("${minutes % 60} мин")
    }.joinToString(" ")
    fun quote(price: BigDecimal) = price.toPlainString().replace('.', ',') + currency
    val move = "$arrow ${pct.toPlainString().replace('.', ',')}% за $duration"
    val prices = "${quote(reference.price)} (${start.format(timeFormat)}) → ${quote(current.price)} (${end.format(timeFormat)}) МСК"
    enqueueStockAlert(stockId, "$move\n$prices")
}

internal fun Connection.enqueueStockAlert(stockId: Int, body: String) {
    // One queue entry per recipient. The null chat is reserved for the configured administrator.
    change("""insert into messages(stock_id, body, chat_id)
        select ?, ?, recipient from (
            select null::bigint as recipient
            union all
            select telegram_id from bot_users
            where not is_blocked and telegram_id > 0 and telegram_id <> ?
        ) audience order by recipient nulls first""",
        stockId, body, appConfig.telegram?.adminId ?: 0L)
}
