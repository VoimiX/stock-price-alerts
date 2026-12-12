package tickerping

import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.*
import tickerping.http.json

class ServiceLifecycleTest : PostgresTest() {
    @Test
    fun isolatedProcessCollectsMetricsAndStopsOnTerm() {
        val builder = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/java", "-cp", System.getProperty("test.classpath"),
            "tickerping.MainKt"
        ).inheritIO()
        builder.environment().apply {
            remove("TELEGRAM_GATEWAY_SECRET")
            remove("TELEGRAM_TOKEN")
            remove("TELEGRAM_CHAT_ID")
            put("HTTP_BIND_HOST", "127.0.0.1")
        }
        val process = builder.start()
        try {
            val url = URI.create("http://127.0.0.1:8080/health").toURL()
            fun report() = url.openConnection().apply {
                connectTimeout = 1000
                readTimeout = 3000
            }.getInputStream().use { json.readTree(it) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
            while (true) {
                assertTrue(process.isAlive && System.nanoTime() < deadline, "Service did not become ready")
                val status = try { report() } catch (_: IOException) { null }
                if (status?.path("status")?.asText() == "UP") {
                    assertFalse(status.required("monitoringEnabled").asBoolean())
                    assertEquals("UP", status.at("/workers/database-metrics/status").asText())
                    val measured = status.at("/database/storage/measuredAt").asText()
                    assertTrue(measured.isNotBlank())
                    assertEquals(measured, report().at("/database/storage/measuredAt").asText())
                    break
                }
                Thread.sleep(200)
            }
        } finally {
            process.destroy()
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("Shutdown deadline exceeded")
            }
        }
    }
}
