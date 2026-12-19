package tickerping

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import tickerping.config.appConfig
import tickerping.admin.registerDashboard
import tickerping.health.HealthState
import tickerping.health.LinuxMetrics
import tickerping.health.healthReport
import tickerping.health.startDatabaseMetrics
import tickerping.http.json
import tickerping.logging.log
import tickerping.monitoring.startMonitor
import tickerping.persistence.closeDatabase
import tickerping.persistence.initialize
import tickerping.persistence.startPriceCleanup
import tickerping.scheduler.jobs
import tickerping.telegram.startTelegram
import tickerping.telegram.registerGateway

fun main() {
    Thread.setDefaultUncaughtExceptionHandler { _, error -> log.error("Необработанная ошибка", error) }
    val config = appConfig
    initialize()
    val bindHost = config.bindHost
    val server = HttpServer.create(InetSocketAddress(bindHost, 8080), 0)
    val httpWorkers = ThreadPoolExecutor(
        4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(16), ThreadPoolExecutor.CallerRunsPolicy()
    )
    server.executor = httpWorkers
    config.admin?.let { registerDashboard(server, it) }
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
    Runtime.getRuntime().addShutdownHook(Thread({
        jobs.requestStop()
        try {
            server.stop(5)
            httpWorkers.shutdownNow()
            jobs.awaitStop(config.shutdownGrace)
        } finally {
            tickerping.ranking.stopRankingRefresh()
            closeDatabase()
        }
    }, "tickerping-shutdown"))
    try {
        startPriceCleanup()
        startDatabaseMetrics()
        LinuxMetrics.start()
        if (config.admin != null) tickerping.health.startMetricHistory()
        config.telegram?.let {
            registerGateway(server, it)

            startMonitor()
            tickerping.ranking.startRankingRefresh()
            tickerping.ranking.startRsi()
            tickerping.ranking.startHeatmap()
            startTelegram(it)
        }
        server.start()
    } catch (error: Throwable) {
        jobs.requestStop()
        server.stop(0)
        httpWorkers.shutdownNow()
        throw error
    }
}
