package tickerping.admin

import com.sun.net.httpserver.HttpExchange
import java.net.InetAddress
import java.sql.SQLException
import java.util.Base64
import tickerping.logging.log
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction

private val countryCode = Regex("[A-Z]{2}")
private val addressLiteral = Regex("[0-9a-fA-F:.]{2,45}")
private val unsafeCharacters = Regex("[\\p{Cc}\\p{Cf}]")
private const val PAGE_SIZE = 15

private fun login(header: String): String {
    if (!header.startsWith("Basic ", true)) return ""
    val bytes = try {
        Base64.getDecoder().decode(header.substring(6).trim())
    } catch (_: IllegalArgumentException) {
        return ""
    }
    try {
        val split = bytes.indexOf(':'.code.toByte())
        if (split <= 0) return ""
        return String(bytes, 0, split, Charsets.UTF_8).replace(unsafeCharacters, "").take(128)
    } finally {
        bytes.fill(0)
    }
}

internal fun recordFailedLogin(exchange: HttpExchange, header: String) {
    if (header.isBlank()) return
    val peer = exchange.remoteAddress.address
    // Only the local reverse proxy may supply client metadata.
    val forwarded = if (peer.isLoopbackAddress) exchange.requestHeaders.getFirst("X-Real-IP")
        ?.takeIf { addressLiteral.matches(it) && (':' in it || it.count { c -> c == '.' } == 3) }
        ?.let { runCatching { InetAddress.getByName(it) }.getOrNull() } else null
    val country = if (forwarded == null) null else
        exchange.requestHeaders.getFirst("X-Geo-Country")?.takeIf(countryCode::matches)
    try {
        transaction {
            createStatement().use { it.execute("set local statement_timeout = '1s'") }
            change("""insert into admin_login_failures(login,ip,country)
                values (nullif(?,''),?::inet,nullif(?,''))""",
                login(header), (forwarded ?: peer).hostAddress, country.orEmpty())
        }
    } catch (_: SQLException) {
        log.warn("Не удалось сохранить событие входа в админку")
    }
}

internal fun failedLogins(before: Long): Map<String, Any> = transaction {
    isReadOnly = true
    val entries = rows("""select id, attempted_at, login, host(ip), country from admin_login_failures
        where id < ? and attempted_at >= now() - interval '30 days' order by id desc limit ?""",
        before, PAGE_SIZE + 1) {
        mapOf("id" to it.getLong(1), "time" to it.getTimestamp(2).toInstant().toString(),
            "login" to it.getString(3), "ip" to it.getString(4), "country" to it.getString(5))
    }
    mapOf("items" to entries.take(PAGE_SIZE), "more" to (entries.size > PAGE_SIZE))
}
