package tickerping.ranking

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tickerping.market.Market
import tickerping.notification.enqueueStockAlert
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.scheduler.loop

private val quoteTime = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Moscow"))

internal enum class RsiZone { LOW, NORMAL, HIGH }

internal fun rsiZone(value: Double, previous: RsiZone?): RsiZone = when {
    value <= 30 || (previous == RsiZone.LOW && value < 32) -> RsiZone.LOW
    value >= 70 || (previous == RsiZone.HIGH && value > 68) -> RsiZone.HIGH
    else -> RsiZone.NORMAL
}

private fun Double.display() = BigDecimal.valueOf(this).setScale(1, RoundingMode.HALF_UP)
    .toPlainString().replace('.', ',')

private data class Reading(val input: IndicatorInput, val previous: Double?, val zone: RsiZone?)

internal fun Connection.refreshRsi(now: Instant) {
    val market = Market.MOEX.name
    change("""delete from rsi_state r using stocks s where s.id=r.stock_id and s.market=?
        and not exists (select 1 from watches w where w.symbol=s.market || ':' || s.symbol)""", market)
    val changed = rows("""select s.id, s.symbol, p.ts, p.price, r.rsi, r.zone
        from stocks s
        cross join lateral (select ts, price from prices where stock_id=s.id order by ts desc limit 1) p
        left join rsi_state r on r.stock_id=s.id
        where s.market=? and (r.ts is null or p.ts > r.ts)
        and exists (select 1 from watches w where w.symbol=s.market || ':' || s.symbol)""", market) {
        Reading(IndicatorInput(Market.MOEX.symbol(it.getString(2)), it.getInt(1), it.getLong(3), it.getDouble(4)),
            it.getObject(5) as Double?, it.getString(6)?.let(RsiZone::valueOf))
    }
    // Bound each history query on a cold database while keeping one atomic refresh.
    val indicators = buildMap {
        for (batch in changed.chunked(5)) {
            putAll(indicatorsFor(batch.map { it.input }))
        }
    }
    for ((input, previous, oldZone) in changed) {
        val value = indicators.getValue(input.symbol).rsi
        val zone = value?.let { rsiZone(it, oldZone) } ?: RsiZone.NORMAL
        val saved = change("""insert into rsi_state(stock_id, ts, rsi, zone) values (?, ?, nullif(?, -1.0), ?)
            on conflict(stock_id) do update set ts=excluded.ts, rsi=excluded.rsi, zone=excluded.zone
            where rsi_state.ts < excluded.ts""", input.id, input.ts, value ?: -1.0, zone.name)
        if (saved == 0 || previous == null || value == null || zone == oldZone) continue
        if (now.epochSecond - input.ts !in 0L..1800L) continue
        val event = when (zone) {
            RsiZone.LOW -> "Вход в зону перепроданности"
            RsiZone.HIGH -> "Вход в зону перекупленности"
            RsiZone.NORMAL -> if (oldZone == RsiZone.LOW) "Выход из зоны перепроданности" else "Выход из зоны перекупленности"
        }
        val price = BigDecimal.valueOf(input.price).stripTrailingZeros().toPlainString().replace('.', ',')
        enqueueStockAlert(input.id, "$event\nRSI(14) ${previous.display()} → ${value.display()}\n" +
            "$price ₽ · ${quoteTime.format(Instant.ofEpochSecond(input.ts))} МСК")
    }
}

internal fun startRsi() {
    if (Market.MOEX in Market.enabled) loop("rsi", 30000, timeoutSeconds = 150, retryDelay = 30000) {
        transaction { refreshRsi(Instant.now()) }
    }
}

internal fun Connection.rsiReport(): String {
    if (Market.MOEX !in Market.enabled) return "Мониторинг MOEX выключен."
    val values = rows("""select distinct w.symbol, r.rsi, r.ts from watches w
        left join stocks s on w.symbol=s.market || ':' || s.symbol
        left join rsi_state r on r.stock_id=s.id
        where w.symbol like ? order by r.rsi, w.symbol""", Market.MOEX.symbol("%")) {
        RsiRow(it.getString(1).substringAfter(':'), it.getObject(2) as Double?, it.getLong(3))
    }
    return formatRsi(values)
}

internal data class RsiRow(val ticker: String, val value: Double?, val ts: Long)

private fun stockCount(n: Int): String = when {
    n % 100 in 11..14 -> "$n акций"
    n % 10 == 1 -> "$n акция"
    n % 10 in 2..4 -> "$n акции"
    else -> "$n акций"
}

private fun quoteRange(first: Long, last: Long): String {
    val start = quoteTime.format(Instant.ofEpochSecond(first))
    val end = quoteTime.format(Instant.ofEpochSecond(last))
    return when {
        start == end -> start
        start.substringBefore(' ') == end.substringBefore(' ') ->
            start.substringBefore(' ') + " · " + start.substringAfter(' ') + "–" + end.substringAfter(' ')
        else -> "$start–$end"
    }
}

internal fun formatRsi(values: List<RsiRow>): String {
    if (values.isEmpty()) return "Список акций MOEX пуст."
    val available = values.filter { it.value != null }
    return buildString {
        append("RSI(14) · MOEX · Дневной")
        if (available.isNotEmpty()) {
            val latest = available.maxOf { it.ts }
            val cutoff = latest - 1800
            val first = available.filter { it.ts >= cutoff }.minOf { it.ts }
            append("\n🕒 ${quoteRange(first, latest)} МСК")

            fun group(title: String, entries: List<RsiRow>) {
                append("\n\n$title · ${stockCount(entries.size)}")
                if (entries.isEmpty()) append("\nНет акций")
                for ((ticker, value, ts) in entries) {
                    append("\n$ticker · ${requireNotNull(value).display()}")
                    if (ts < cutoff) append(" · ${quoteTime.format(Instant.ofEpochSecond(ts))}")
                }
            }
            group("🟢 Перепроданность ≤ 30", available.filter { it.value!! <= 30 })
            group("🔴 Перекупленность ≥ 70", available.filter { it.value!! >= 70 }.asReversed())
        }
        if (available.size < values.size) append("\n\nНет данных RSI для ${values.size - available.size} из ${values.size} бумаг.")
    }
}
