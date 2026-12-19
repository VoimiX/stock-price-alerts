package tickerping.market.moex

import com.fasterxml.jackson.databind.JsonNode
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import tickerping.http.request
import tickerping.market.Market
import tickerping.market.Quote

private val moscow = ZoneId.of("Europe/Moscow")

private val moexTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(moscow)
private const val MOEX_PAGE_SIZE = 500

private fun queryTime(time: Instant) = moexTime.format(time).replace(" ", "%20")

internal fun moexPage(url: String): JsonNode {
    val rows = request(url).path("candles").path("data")
    if (!rows.isArray) throw java.io.IOException("Invalid MOEX candles response")
    return rows
}

fun moexQuotes(
    instrument: String, since: Instant, until: Instant,
    page: (String) -> JsonNode = ::moexPage
): List<Quote> {
    require(Market.fromSymbol(instrument) == Market.MOEX)
    // ISS filters inclusive minute starts. The database cursor is the previous minute's end.
    val firstBegin = since.truncatedTo(ChronoUnit.MINUTES)
    val lastBegin = until.truncatedTo(ChronoUnit.MINUTES).minusSeconds(60)
    if (firstBegin > lastBegin) return emptyList()

    val symbol = instrument.substringAfter(':')
    val url = "https://iss.moex.com/iss/engines/stock/markets/shares/boards/TQBR/securities/$symbol/candles.json"
    val query = "?interval=1&iss.meta=off&candles.columns=begin,close,open,value" +
        "&from=${queryTime(firstBegin)}&till=${queryTime(lastBegin)}&limit=$MOEX_PAGE_SIZE"
    val result = mutableListOf<Quote>()
    var start = 0
    while (true) {
        val rows = page("$url$query&start=$start")
        for (row in rows) {
            val end = LocalDateTime.parse(row[0].asText().replace(' ', 'T')).atZone(moscow).toEpochSecond() + 60
            val price = row[1].decimalValue()
            if (end > since.epochSecond && end <= until.epochSecond && price.signum() > 0) {
                val open = row.path(2).decimalValue().takeIf { it.signum() > 0 }
                val turnover = row.path(3).takeIf { it.isNumber }?.decimalValue()?.takeIf { it.signum() >= 0 }
                result.add(Quote(end, price, open, turnover))
            }
        }
        if (rows.size() < MOEX_PAGE_SIZE) break
        start += rows.size()
    }
    return result
}
