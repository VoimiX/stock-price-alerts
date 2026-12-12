package tickerping.market.us

import java.net.URLEncoder
import java.time.Instant
import tickerping.config.appConfig
import tickerping.http.request
import tickerping.market.Quote
import tickerping.scheduler.jobs

internal fun usPages(symbols: List<String>, start: Instant, end: Instant, save: (String, List<Quote>) -> Unit) {
    val headers = mapOf("APCA-API-KEY-ID" to appConfig.monitoring.alpacaKey,
        "APCA-API-SECRET-KEY" to appConfig.monitoring.alpacaSecret)
    val url = "https://data.alpaca.markets/v2/stocks/bars?symbols=${symbols.joinToString(",")}" +
        "&timeframe=1Min&feed=sip&adjustment=raw&limit=10000&start=$start&end=$end"
    var token = ""
    do {
        if (jobs.stopping) throw InterruptedException()
        val page = request(url + token, headers)
        for ((symbol, rows) in page.required("bars").fields()) {
            require(symbol in symbols)
            save(symbol, rows.map { Quote(Instant.parse(it.required("t").asText()).epochSecond + 60,
                it.required("c").decimalValue()) }.filter { it.price.signum() > 0 })
        }
        token = page["next_page_token"]?.takeUnless { it.isNull }?.asText()?.let {
            "&page_token=" + URLEncoder.encode(it, Charsets.UTF_8)
        }.orEmpty()
    } while (token.isNotEmpty())
}
