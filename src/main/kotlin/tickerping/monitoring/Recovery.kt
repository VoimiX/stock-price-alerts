package tickerping.monitoring

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Duration
import tickerping.market.Market
import tickerping.persistence.change
import tickerping.persistence.rows

private const val RECOVERY_SECONDS = 30 * 60L

internal fun Connection.prepareRecovery(market: Market, now: Long): Set<String> {
    val pattern = market.symbol("%")
    val last = rows("select finished from quote_polls where market=? for update", market.name) {
        it.getLong(1)
    }.singleOrNull() ?: return emptySet()
    change("""delete from recovery r where r.symbol like ?
        and not exists (select 1 from watches w where w.symbol=r.symbol)""", pattern)
    if (now - last >= RECOVERY_SECONDS) {
        // Persist the pre-outage close before either loader commits its first page.
        change("""insert into recovery(symbol, stopped_at, base_ts, base_price)
            select w.symbol, ?, p.ts, p.price
            from (select distinct symbol from watches where symbol like ?) w
            join stocks s on w.symbol=s.market || ':' || s.symbol
            cross join lateral (select ts,price from prices where stock_id=s.id order by ts desc limit 1) p
            on conflict(symbol) do nothing""", last, pattern)
    }
    return rows("select symbol from recovery where symbol like ?", pattern) { it.getString(1) }.toSet()
}

internal fun Connection.completeTicker(symbol: String, stockId: Int, signal: Boolean) {
    change("""update recovery r set ready=true, triggered=r.triggered or ?,
        loaded=(select count(*) from prices where stock_id=? and ts>r.base_ts),
        final_price=(select price from prices where stock_id=? order by ts desc limit 1)
        where r.symbol=?""", signal, stockId, stockId, symbol)
}

private data class Recovered(
    val symbol: String, val stoppedAt: Long, val loaded: Long, val move: BigDecimal?, val reported: Boolean
)

internal fun Connection.finishRecovery(market: Market, resumedAt: Long) {
    val pattern = market.symbol("%")
    val completed = rows("""delete from recovery where symbol like ? and ready
        returning symbol, stopped_at, loaded, reported,
        case when triggered or abs(final_price-base_price)*100 >
            base_price*(select min(threshold) from watches w where w.symbol=recovery.symbol)
        then (final_price-base_price)*100/nullif(base_price,0) end""", pattern) {
        Recovered(it.getString(1), it.getLong(2), it.getLong(3), it.getBigDecimal(5), it.getBoolean(4))
    }.filterNot { it.reported }
    if (completed.isEmpty()) return
    val pending = change("update recovery set reported=true where symbol like ? and not reported", pattern)
    val gap = Duration.ofSeconds(resumedAt - completed.minOf { it.stoppedAt })
    val moves = completed.filter { it.move != null }.sortedByDescending { it.move?.abs() }
    val body = buildString {
        appendLine("Мониторинг $market восстановлен")
        appendLine("Перерыв: ${gap.toDays()} д ${gap.toHoursPart()} ч ${gap.toMinutesPart()} мин")
        appendLine("Загружено котировок: ${completed.sumOf { it.loaded }}")
        if (pending > 0) appendLine("Ожидают повторной загрузки: $pending")
        if (moves.isEmpty()) appendLine("Изменений выше порога нет.")
        else {
            appendLine()
            appendLine("Изменения за перерыв")
            for (item in moves) {
                val pct = requireNotNull(item.move).setScale(2, RoundingMode.HALF_UP)
                val line = item.symbol.substringAfter(':') + " " + (if (pct.signum() > 0) "+" else "") +
                    pct.toPlainString().replace('.', ',') + "%"
                if (length + line.length > 3900) {
                    appendLine("Полный список не поместился в сообщение.")
                    break
                }
                appendLine(line)
            }
        }
        append("Мониторинг продолжен.")
    }
    change("insert into messages(body) values (?)", body)
}
