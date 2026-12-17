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
        Triple(it.getString(1).substringAfter(':'), it.getObject(2) as Double?, it.getLong(3))
    }
    if (values.isEmpty()) return "Список акций MOEX пуст."
    val available = values.mapNotNull { (ticker, value, ts) -> value?.let { Triple(ticker, it, ts) } }
    return buildString {
        append("RSI(14) · MOEX · дневной")
        fun group(title: String, entries: List<Triple<String, Double, Long>>) {
            append("\n\n$title")
            if (entries.isEmpty()) append("\nНет акций")
            for ((ticker, value, ts) in entries) {
                append("\n$ticker · RSI ${value.display()} · ${quoteTime.format(Instant.ofEpochSecond(ts))}")
            }
        }
        if (available.isNotEmpty()) {
            group("Перепроданность ≤ 30", available.filter { it.second <= 30 })
            group("Перекупленность ≥ 70", available.filter { it.second >= 70 }.asReversed())
            append("\n\nВремя котировок по Москве. Выход из зон — на 32 и 68.")
        }
        if (available.size < values.size) append("\n\nНет данных RSI для ${values.size - available.size} из ${values.size} бумаг.")
    }
}
