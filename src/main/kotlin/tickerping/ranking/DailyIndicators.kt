package tickerping.ranking

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import kotlin.math.sqrt
import tickerping.market.Market
import tickerping.persistence.rows

private const val RSI_PERIOD = 14
private const val BAND_PERIOD = 20
private val moscow = ZoneId.of("Europe/Moscow")

internal data class Bands(val lower: Double, val upper: Double)

internal data class DailyIndicators(val rsi: Double?, val bands: Bands?) {
    fun description(): String = listOfNotNull(
        rsi?.let { "RSI(14) ${decimal(it, 1)}" },
        bands?.let { "BB(20, 2) ${decimal(it.lower, 2)}–${decimal(it.upper, 2)} ₽" }
    ).joinToString(" · ")

    private fun decimal(value: Double, scale: Int) =
        BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).toPlainString().replace('.', ',')
}

// Chronological daily prices, including the latest available minute of the last day.
internal fun dailyIndicators(prices: List<Double>): DailyIndicators {
    val bands = if (prices.size < BAND_PERIOD) null else {
        val window = prices.takeLast(BAND_PERIOD)
        val mean = window.average()
        val width = 2 * sqrt(window.sumOf { (it - mean) * (it - mean) } / BAND_PERIOD)
        Bands(mean - width, mean + width)
    }
    return DailyIndicators(wilderRsi(prices), bands)
}

private fun wilderRsi(prices: List<Double>): Double? {
    if (prices.size <= RSI_PERIOD) return null
    var gain = 0.0
    var loss = 0.0
    for (i in 1 until prices.size) {
        val change = prices[i] - prices[i - 1]
        // Seed with arithmetic means, then use Wilder's smoothing.
        val divisor = minOf(i, RSI_PERIOD)
        gain += (maxOf(change, 0.0) - gain) / divisor
        loss += (maxOf(-change, 0.0) - loss) / divisor
    }
    return if (gain + loss == 0.0) null else 100 * gain / (gain + loss)
}

internal fun Connection.indicatorsFor(leaders: List<Mover>): Map<String, DailyIndicators> {
    val stocks = leaders.filter { Market.fromSymbol(it.symbol) == Market.MOEX }
    if (stocks.isEmpty()) return emptyMap()
    // ts marks the end of a minute. A quote stamped midnight belongs to the preceding day.
    val ids = createArrayOf("integer", stocks.map { it.id }.toTypedArray())
    val starts = createArrayOf("bigint", stocks.map {
        Instant.ofEpochSecond(it.ts - 1).atZone(moscow).toLocalDate().atStartOfDay(moscow).toEpochSecond()
    }.toTypedArray())
    val history = try {
        rows("""select s.id, p.price
            from unnest(?::integer[], ?::bigint[]) as s(id, midnight)
            cross join generate_series(1, 45) as d(days_back)
            cross join lateral (
                select price from prices
                where stock_id = s.id and ts > s.midnight - d.days_back * 86400
                    and ts <= s.midnight - (d.days_back - 1) * 86400
                order by ts desc limit 1
            ) p order by s.id, d.days_back desc""", ids, starts) {
            it.getInt(1) to it.getDouble(2)
        }.groupBy({ it.first }, { it.second })
    } finally {
        ids.free()
        starts.free()
    }
    return stocks.associate { it.symbol to dailyIndicators(history[it.id].orEmpty() + it.price) }
}
