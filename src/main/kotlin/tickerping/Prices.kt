package tickerping

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.math.BigDecimal

val json = ObjectMapper()
private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

private val moexClient by lazy {
    val certificates = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType())
    certificates.load(null, null)
    val root = requireNotNull(Quote::class.java.getResourceAsStream("/certificates/moex-root.pem"))
    root.use {
        certificates.setCertificateEntry("moex-root", java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it))
    }
    val trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
    trust.init(certificates)
    val tls = javax.net.ssl.SSLContext.getInstance("TLS")
    tls.init(null, trust.trustManagers, null)
    HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(10)).build()
}

fun request(url: String, headers: Map<String, String> = emptyMap(), body: Any? = null): JsonNode {
    val uri = URI.create(url)
    val http = if (uri.host == "iss.moex.com") moexClient else client
    val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(40))
    headers.forEach { (name, value) -> builder.header(name, value) }
    if (body != null) builder.header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
    val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() !in 200..299) {
        val error = runCatching { json.readTree(response.body()) }.getOrNull()
        throw ApiFailure.from(error, response.statusCode())
    }
    return json.readTree(response.body())
}

data class Quote(val end: Long, val price: BigDecimal)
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
    val query = "?interval=1&iss.meta=off&candles.columns=begin,close" +
        "&from=${queryTime(firstBegin)}&till=${queryTime(lastBegin)}&limit=$MOEX_PAGE_SIZE"
    val result = mutableListOf<Quote>()
    var start = 0
    while (true) {
        val rows = page("$url$query&start=$start")
        for (row in rows) {
            val end = LocalDateTime.parse(row[0].asText().replace(' ', 'T')).atZone(moscow).toEpochSecond() + 60
            val price = row[1].decimalValue()
            if (end > since.epochSecond && end <= until.epochSecond && price.signum() > 0) {
                result.add(Quote(end, price))
            }
        }
        if (rows.size() < MOEX_PAGE_SIZE) break
        start += rows.size()
    }
    return result
}
