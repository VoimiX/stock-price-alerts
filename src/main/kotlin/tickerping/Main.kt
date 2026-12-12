package tickerping

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

fun main() {
    Thread.setDefaultUncaughtExceptionHandler { _, error -> log.error("Необработанная ошибка", error) }
    initialize()
    startPriceCleanup()
    LinuxMetrics.start()
    startTelegram()
    if (!System.getenv("TELEGRAM_TOKEN").isNullOrBlank()) startMonitor()
    val bindHost = System.getenv("HTTP_BIND_HOST") ?: "0.0.0.0"
    val server = HttpServer.create(InetSocketAddress(bindHost, 8080), 0)
    server.createContext("/health") { exchange ->
        val report = healthReport()
        val healthy = report["status"] != HealthState.DOWN
        val plain = exchange.requestHeaders.getFirst("Accept") == "text/plain"
        val body = if (plain) {
            exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
            (if (healthy) "ok\n" else "unavailable\n").toByteArray()
        } else {
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            json.writeValueAsBytes(report)
        }
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(if (healthy) 200 else 503, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
}
