package tickerping.ranking

import java.math.BigDecimal
import java.math.MathContext
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tickerping.market.Market
import tickerping.persistence.rows

private val zone = ZoneId.of("Europe/Moscow")
private val dateFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy")
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)

// MOEX n96571 and n106462: closed weekdays and weekend-format trading days.
private val exceptions = setOf(
    "2026-01-01", "2026-01-02", "2026-01-07", "2026-02-23", "2026-05-01",
    "2026-06-12", "2026-11-04", "2026-12-31", "2027-01-01", "2027-01-07",
    "2027-02-23", "2027-03-08", "2027-11-04", "2027-12-31"
).mapTo(mutableSetOf(), LocalDate::parse)

internal data class MainSession(val day: LocalDate, val active: Boolean) {
    val start = day.atTime(9, 0).atZone(zone).toEpochSecond()
    val end = day.atTime(19, 0).atZone(zone).toEpochSecond()
}

internal fun mainSession(now: Instant): MainSession {
    val local = now.atZone(zone)
    var day = local.toLocalDate()
    if (local.hour < 9) day = day.minusDays(1)
    while (day.dayOfWeek.value > 5 || day in exceptions) day = day.minusDays(1)
    return MainSession(day, day == local.toLocalDate() && local.hour < 19)
}

private data class SessionPrice(
    val symbol: String, val id: Int, val open: BigDecimal?, val first: BigDecimal,
    val last: BigDecimal, val ts: Long
)

internal fun Connection.sessionMovers(now: Instant): List<String> {
    if (Market.MOEX !in Market.enabled) return listOf("Мониторинг Мосбиржи отключён.")
    val session = mainSession(now)
    val day = session.day.format(dateFormat)
    val notice = if (session.active) "" else "⚠️ Основная сессия сейчас не идёт. Данные за последнюю сессию.\n\n"
    // The timestamp is the candle end. 09:00 belongs to premarket, 19:00 still to main.
    val prices = rows("""with bounds as (select ?::bigint as lo, ?::bigint as hi)
        select s.symbol, s.id, a.open_price, a.price, z.price, z.ts
        from stocks s cross join bounds b
        cross join lateral (select open_price, price from prices
            where stock_id=s.id and ts>b.lo and ts<=b.hi order by ts limit 1) a
        cross join lateral (select price, ts from prices
            where stock_id=s.id and ts>b.lo and ts<=b.hi order by ts desc limit 1) z
        where s.market='MOEX' and exists (select 1 from watches w where w.symbol='MOEX:' || s.symbol)
        order by s.symbol""", session.start, minOf(now.epochSecond, session.end)) {
        SessionPrice(it.getString(1), it.getInt(2), it.getBigDecimal(3), it.getBigDecimal(4),
            it.getBigDecimal(5), it.getLong(6))
    }
    if (prices.isEmpty()) return listOf(if (session.active)
        "За основную сессию $day котировок пока нет. Попробуйте /top_session чуть позже."
        else "⚠️ Основная сессия сейчас не идёт. Нет котировок за $day.")
    val latest = timeFormat.format(Instant.ofEpochSecond(prices.maxOf { it.ts }))
    val moves = prices.mapNotNull { p ->
        val base = p.open ?: p.first
        val delta = (p.last - base).movePointRight(2)
        if (base.signum() <= 0 || delta.abs() < base) return@mapNotNull null
        Mover(Market.MOEX.symbol(p.symbol), delta.divide(base, MathContext.DECIMAL128),
            p.id, p.ts, p.last.toDouble(), base, p.last)
    }.sortedByDescending { it.pct.abs() }
    val basis = if (prices.any { it.open == null }) "Где нет цены открытия, взята цена закрытия первой минуты."
        else "Изменение с открытия основной сессии."
    return renderMovers(moves, "основную сессию $day")
        .ifEmpty { listOf("За основную сессию $day нет изменений от 1%.") }
        .map { "$notice$it\n\nКотировки на $latest МСК. $basis" }
}
