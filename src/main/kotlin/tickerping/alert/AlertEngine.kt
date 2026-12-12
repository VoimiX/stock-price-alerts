package tickerping.alert

import java.math.BigDecimal
import tickerping.market.Quote

internal const val MIN_INTERVAL_SECONDS = 300L

internal data class AlertRule(val days: Int, val threshold: BigDecimal) {
    val windowSeconds = days * 86400L
}

// The repository supplies extrema for the inclusive window ending five minutes before current.
internal data class PriceWindow(val current: Quote, val low: BigDecimal?, val high: BigDecimal?)
internal data class Signal(val base: BigDecimal, val anchor: Quote?)

internal object AlertEngine {
    fun evaluate(rule: AlertRule, window: PriceWindow, previous: Quote?): Signal? {
        val (current, low, high) = window
        val anchor = previous?.takeIf { current.end - it.end <= rule.windowSeconds }
        val base = if (anchor != null) {
            if (current.end - anchor.end < MIN_INTERVAL_SECONDS) return null
            anchor.price
        } else {
            // Compare relative moves by cross multiplication to avoid rounding.
            listOfNotNull(low, high).maxWithOrNull { a, b ->
                ((current.price - a).abs() * b).compareTo((current.price - b).abs() * a)
            } ?: return null
        }
        if ((current.price - base).abs() * BigDecimal(100) <= base * rule.threshold) return null
        return Signal(base, anchor)
    }
}
