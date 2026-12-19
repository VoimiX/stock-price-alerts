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
    return execute(http, builder.build())
}

internal fun sendPhoto(url: String, chat: String, caption: String, photo: ByteArray): JsonNode {
    val boundary = "tp-" + java.util.UUID.randomUUID()
    val prefix = buildString {
        for ((key, value) in listOf("chat_id" to chat, "caption" to caption)) {
            append("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n$value\r\n")
        }
        append("--$boundary\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"map.png\"\r\n")
        append("Content-Type: image/png\r\n\r\n")
    }
    val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(40))
        .header("Content-Type", "multipart/form-data; boundary=$boundary")
        .POST(HttpRequest.BodyPublishers.ofByteArrays(listOf(
            prefix.toByteArray(), photo, "\r\n--$boundary--\r\n".toByteArray()))).build()
    return execute(client, request)
}

private fun execute(http: HttpClient, request: HttpRequest): JsonNode {
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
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
