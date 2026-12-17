package tickerping.ranking

import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import tickerping.market.Market
import tickerping.persistence.rows

private const val RSI_PERIOD = 14
private const val EMA_PERIOD = 20
private val moscow = ZoneId.of("Europe/Moscow")

internal data class DailyIndicators(val rsi: Double?, val ema: Double?, val lastPrice: Double?) {
    fun description(): String = listOfNotNull(
        rsi?.let { "RSI($RSI_PERIOD) ${decimal(it, 1)}" },
        ema?.let { "EMA($EMA_PERIOD) ${decimal(it, 2)} ₽" }
    ).joinToString(" · ") + priceComparison()

    private fun priceComparison(): String {
        if (ema == null || ema <= 0 || lastPrice == null) return ""
        val pct = 100 * abs(lastPrice - ema) / ema
        val difference = decimal(pct, 2)
        return when {
            pct < 0.005 -> "\nЦена на уровне EMA"
            lastPrice > ema -> "\nЦена выше EMA на $difference%"
            else -> "\nЦена ниже EMA на $difference%"
        }
    }

    private fun decimal(value: Double, scale: Int) =
        BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).toPlainString().replace('.', ',')
}

// Chronological daily prices, including the latest available minute of the last day.
internal fun dailyIndicators(prices: List<Double>) =
    DailyIndicators(wilderRsi(prices), exponentialAverage(prices), prices.lastOrNull())

private fun exponentialAverage(prices: List<Double>): Double? {
    if (prices.size < EMA_PERIOD) return null
    val weight = 2.0 / (EMA_PERIOD + 1)
    var average = prices.take(EMA_PERIOD).average()
    for (i in EMA_PERIOD until prices.size) {
        average += weight * (prices[i] - average)
    }
    return average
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

internal data class IndicatorInput(val symbol: String, val id: Int, val ts: Long, val price: Double)

internal fun Connection.indicatorsFor(leaders: List<IndicatorInput>): Map<String, DailyIndicators> {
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
