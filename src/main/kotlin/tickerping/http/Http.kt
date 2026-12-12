package tickerping.http

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.*
import tickerping.market.Quote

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

internal class ApiFailure(val code: Int, val retryAfter: Long?) : IOException("HTTP $code") {
    companion object {
        fun from(error: JsonNode?, status: Int): ApiFailure {
            val code = error?.path("error_code")?.asInt(status) ?: status
            val delay = error?.path("parameters")?.path("retry_after")?.asLong()
            return ApiFailure(code, delay?.takeIf { it > 0 })
        }
    }
}
