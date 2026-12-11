package tickerping

import java.time.Instant

internal data class QuoteCursor(val symbol: String, val since: Long, val recovering: Boolean = false)

internal interface QuoteLoader {
    val market: Market
    fun load(cursors: List<QuoteCursor>, now: Instant, oldest: Long): LoadResult?
}
