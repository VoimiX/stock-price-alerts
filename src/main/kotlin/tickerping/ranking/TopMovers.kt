package tickerping.ranking

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import tickerping.market.Market
import tickerping.persistence.rows

private const val TOP_LIMIT = 5

internal data class Mover(val symbol: String, val pct: BigDecimal, val id: Int, val ts: Long, val price: Double,
    val base: BigDecimal? = null, val last: BigDecimal? = null)

internal enum class TopPeriod(val command: String, val days: Long, val label: String, val ttl: Duration) {
    DAY("/top", 1, "24 часа", Duration.ofMinutes(2)),
    SESSION("/top_session", 0, "основную сессию", Duration.ofMinutes(2)),
    WEEK("/top_week", 7, "7 дней", Duration.ofHours(1)),
    MONTH("/top_month", 30, "30 дней", Duration.ofHours(2))
}

internal fun Connection.topMovers(period: TopPeriod, now: Instant = Instant.now()): List<String> {
    if (period == TopPeriod.SESSION) return sessionMovers(now)
    val markets = createArrayOf("text", Market.enabled.map { it.name }.toTypedArray())
    val moves = try {
        rows("""with watched as (
                select distinct symbol from watches where split_part(symbol, ':', 1) = any(?)
            ), bounds as (select ?::bigint as start_ts, ?::bigint as end_ts)
            select w.symbol, (z.price - a.price) * 100 / a.price as pct, s.id, z.ts, z.price
            from watched w join stocks s on w.symbol = s.market || ':' || s.symbol
            cross join bounds b
            cross join lateral (select price, ts from prices
                where stock_id=s.id and ts <= b.start_ts
                order by ts desc limit 1) a
            cross join lateral (select price, ts from prices
                where stock_id=s.id and ts > b.start_ts and ts <= b.end_ts
                order by ts desc limit 1) z
            where a.price > 0 and abs(z.price - a.price) * 100 >= a.price
            order by abs((z.price - a.price) * 100 / a.price) desc, w.symbol""",
            markets, now.epochSecond - period.days * 86400, now.epochSecond) {
            Mover(it.getString(1), it.getBigDecimal(2), it.getInt(3), it.getLong(4), it.getDouble(5))
        }
    } finally {
        markets.free()
    }
    return renderMovers(moves, period.label)
}

internal fun Connection.renderMovers(moves: List<Mover>, label: String): List<String> {
    val groups = listOf("🟩 Топ-$TOP_LIMIT по росту" to 1, "🟥 Топ-$TOP_LIMIT по падению" to -1).map { (title, sign) ->
        title to moves.filter { it.pct.signum() == sign }.take(TOP_LIMIT)
    }.filter { it.second.isNotEmpty() }
    val indicators = indicatorsFor(groups.flatMap { it.second }.map {
        IndicatorInput(it.symbol, it.id, it.ts, it.price)
    })
    return groups.map { (title, leaders) ->
        leaders.joinToString("\n\n", prefix = "$title за $label:\n") { move ->
            val (symbol, pct) = move
            val value = pct.setScale(2, RoundingMode.HALF_UP).toPlainString().replace('.', ',')
            val ticker = symbol.removePrefix(Market.MOEX.symbol(""))
            val line = "$ticker  ${if (pct.signum() > 0) "+" else ""}$value%"
            val details = indicators[symbol]?.description().orEmpty()
            val prices = if (move.base != null && move.last != null) {
                fun rub(p: BigDecimal) = p.stripTrailingZeros().toPlainString().replace('.', ',') + " ₽"
                "\n" + rub(move.base) + " → " + rub(move.last)
            } else ""
            line + prices + if (details.isEmpty()) "" else "\n$details"
        }
    }
}
