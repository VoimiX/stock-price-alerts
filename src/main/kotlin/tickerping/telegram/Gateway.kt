package tickerping.telegram

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.security.MessageDigest
import java.time.Instant
import tickerping.config.TelegramConfig
import tickerping.health.HealthState
import tickerping.health.WorkerPulse
import tickerping.health.workers
import tickerping.http.json
import tickerping.logging.log
import tickerping.scheduler.jobs

private const val MAX_BYTES = 1_048_576

internal fun registerGateway(server: HttpServer, config: TelegramConfig) {
    val secret = config.gatewaySecret ?: return
    val expected = "Bearer $secret".toByteArray()
    workers["telegram"] = WorkerPulse(Instant.now().epochSecond, 90)
    server.createContext("/internal/telegram") { exchange ->
        exchange.use {
            val status = try {
                receive(it, expected, config.adminId)
            } catch (e: Exception) {
                log.warn("Ошибка приёма обновления Telegram", e)
                503
            }
            it.sendResponseHeaders(status, -1)
        }
    }
}

private fun receive(exchange: HttpExchange, expected: ByteArray, admin: Long): Int {
    if (exchange.requestMethod != "POST" || exchange.requestURI.path != "/internal/telegram") return 404
    val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty().toByteArray()
    if (!exchange.remoteAddress.address.isLoopbackAddress || !MessageDigest.isEqual(expected, auth)) return 403
    if (jobs.stopping) return 503
    val body = exchange.requestBody.readNBytes(MAX_BYTES + 1)
    if (body.size > MAX_BYTES) return 413
    val now = Instant.now().epochSecond
    workers.computeIfPresent("telegram") { _, pulse -> pulse.copy(lastSuccess = now) }
    // Empty requests are heartbeats after successful long polls, including idle ones.
    if (body.isEmpty()) return 204
    val deadline = exchange.requestHeaders.getFirst("X-Deadline-Ms")?.toLongOrNull() ?: return 400
    if (deadline <= System.currentTimeMillis()) return 504
    val update = json.readTree(body)
    if (!update.path("update_id").isIntegralNumber || !update.path("update_id").canConvertToLong()) return 400
    if (workers["delivery"]?.state(now) == HealthState.DOWN) return 503
    // Acknowledge only after the response and update receipt have committed together.
    return if (routeUpdate(update, admin, minOf(deadline, System.currentTimeMillis() + 4000))) 204 else 503
}
