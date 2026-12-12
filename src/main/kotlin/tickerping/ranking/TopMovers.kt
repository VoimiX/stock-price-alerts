package tickerping.ranking

import java.math.RoundingMode
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import tickerping.market.Market
import tickerping.persistence.rows

private const val TOP_LIMIT = 5

internal enum class TopPeriod(val command: String, val days: Long, val label: String, val ttl: Duration) {
    DAY("/top", 1, "24 часа", Duration.ofMinutes(2)),
    WEEK("/top_week", 7, "7 дней", Duration.ofHours(1)),
    MONTH("/top_month", 30, "30 дней", Duration.ofHours(2))
}

internal fun Connection.topMovers(period: TopPeriod, now: Instant = Instant.now()): String {
    val markets = createArrayOf("text", Market.enabled.map { it.name }.toTypedArray())
    val moves = try {
        rows("""with watched as (
                select distinct symbol from watches where split_part(symbol, ':', 1) = any(?)
            ), bounds as (select ?::bigint as start_ts, ?::bigint as end_ts)
            select w.symbol, (z.price - a.price) * 100 / a.price as pct
            from watched w join stocks s on w.symbol = s.market || ':' || s.symbol
            cross join bounds b
            cross join lateral (select price from prices
                where stock_id=s.id and ts <= b.start_ts
                order by ts desc limit 1) a
            cross join lateral (select price from prices
                where stock_id=s.id and ts > b.start_ts and ts <= b.end_ts
                order by ts desc limit 1) z
            where a.price > 0 and abs(z.price - a.price) * 100 >= a.price
            order by abs((z.price - a.price) * 100 / a.price) desc, w.symbol""",
            markets, now.epochSecond - period.days * 86400, now.epochSecond) {
            it.getString(1) to it.getBigDecimal(2)
        }
    } finally {
        markets.free()
    }
    return listOf("росту" to 1, "падению" to -1).mapNotNull { (title, sign) ->
        val leaders = moves.filter { it.second.signum() == sign }.take(TOP_LIMIT)
        if (leaders.isEmpty()) return@mapNotNull null
        leaders.joinToString("\n", prefix = "Топ-$TOP_LIMIT по $title за ${period.label}:\n") { (symbol, pct) ->
            val value = pct.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',')
            "$symbol  ${if (sign > 0) "+" else ""}$value%"
        }
    }.joinToString("\n\n")
}
