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
import tickerping.persistence.connection
import tickerping.scheduler.jobs

private const val MAX_BYTES = 1_048_576

internal fun registerGateway(
    server: HttpServer,
    config: TelegramConfig,
    databaseReady: () -> Boolean = { connection().use { it.isValid(1) } }
) {
    val secret = config.gatewaySecret ?: return
    val expected = "Bearer $secret".toByteArray()
    workers["telegram"] = WorkerPulse(Instant.now().epochSecond, 90)
    fun endpoint(method: String, path: String, handle: (HttpExchange) -> Int) {
        server.createContext(path) { exchange ->
            exchange.use {
                val status = try {
                    when {
                        it.requestURI.path != path -> 404
                        it.requestMethod != method -> 405
                        !authorized(it, expected) -> 403
                        jobs.stopping -> 503
                        else -> handle(it)
                    }
                } catch (e: Exception) {
                    log.warn("Ошибка обработки $path", e)
                    503
                }
                it.responseHeaders.set("Cache-Control", "no-store")
                it.sendResponseHeaders(status, -1)
            }
        }.filters.add(tickerping.health.ApiTiming)
    }

    endpoint("GET", "/ready") {
        val started = System.nanoTime()
        try {
            recordHeartbeat()
            if (workers["delivery"]?.state(Instant.now().epochSecond) == HealthState.UP &&
                databaseReady() && !jobs.stopping) 204 else 503
        } finally {
            val elapsed = (System.nanoTime() - started) / 1_000_000
            if (elapsed >= 1000) log.warn("Медленная проверка /ready · $elapsed мс")
        }
    }
    endpoint("POST", "/internal/telegram") { receive(it, config.adminId) }
}

private fun authorized(exchange: HttpExchange, expected: ByteArray): Boolean {
    val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty().toByteArray()
    return exchange.remoteAddress.address.isLoopbackAddress && MessageDigest.isEqual(expected, auth)
}

private fun recordHeartbeat() {
    val now = Instant.now().epochSecond
    workers.computeIfPresent("telegram") { _, pulse -> pulse.copy(lastSuccess = now) }
}

private fun receive(exchange: HttpExchange, admin: Long): Int {
    val body = exchange.requestBody.readNBytes(MAX_BYTES + 1)
    if (body.size > MAX_BYTES) return 413
    recordHeartbeat()
    // Accept empty heartbeats from older gateways during a rolling upgrade.
    if (body.isEmpty()) return 204
    val deadline = exchange.requestHeaders.getFirst("X-Deadline-Ms")?.toLongOrNull() ?: return 400
    if (deadline <= System.currentTimeMillis()) return 504
    val update = json.readTree(body)
    if (!update.path("update_id").isIntegralNumber || !update.path("update_id").canConvertToLong()) return 400
    if (workers["delivery"]?.state(Instant.now().epochSecond) == HealthState.DOWN) return 503
    // Acknowledge only after the response and update receipt have committed together.
    return if (routeUpdate(update, admin, minOf(deadline, System.currentTimeMillis() + 4000))) 204 else 503
}
