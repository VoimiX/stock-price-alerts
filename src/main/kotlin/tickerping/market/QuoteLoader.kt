package tickerping.market

import java.time.Instant
import tickerping.monitoring.LoadResult

internal data class QuoteCursor(val symbol: String, val since: Long, val recovering: Boolean = false)

internal interface QuoteLoader {
    val market: Market
    fun load(cursors: List<QuoteCursor>, now: Instant): LoadResult?
}
