package tickerping

import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.sql.SQLTimeoutException
import kotlin.test.*
import tickerping.config.AppConfig
import tickerping.config.TelegramConfig
import tickerping.health.WorkerPulse
import tickerping.health.workers
import tickerping.http.json
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.telegram.processUpdate
import tickerping.telegram.registerGateway

class GatewayTest : PostgresTest() {
    private val secret = "a".repeat(64)

    @Test
    fun readinessRequiresAuthenticationDatabaseAndDispatcher() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val previous = workers.remove("delivery")
        val databaseUp = java.util.concurrent.atomic.AtomicBoolean(true)
        registerGateway(server, TelegramConfig("test", 7, secret)) {
            databaseUp.get() && tickerping.persistence.connection().use { it.isValid(1) }
        }
        server.start()
        try {
            fun probe(key: String = secret, path: String = "/ready", method: String = "GET"): Int {
                val url = URI.create("http://127.0.0.1:${server.address.port}$path").toURL()
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = method
                conn.readTimeout = 5000
                conn.setRequestProperty("Authorization", "Bearer $key")
                return try { conn.responseCode } finally { conn.disconnect() }
            }
            assertEquals(403, probe("wrong"))
            assertEquals(405, probe(method = "POST"))
            assertEquals(404, probe(path = "/ready/other"))
            assertNull(workers["telegram"]?.lastSuccess)
            assertEquals(503, probe())
            val now = java.time.Instant.now().epochSecond
            workers["delivery"] = WorkerPulse(now, 90)
            assertEquals(503, probe())
            workers["delivery"] = WorkerPulse(now, 90, now)
            databaseUp.set(false)
            assertEquals(503, probe())
            databaseUp.set(true)
            assertEquals(204, probe())
            assertNotNull(workers["telegram"]?.lastSuccess)
            assertTrue(messages().isEmpty())
        } finally {
            server.stop(0)
            workers.remove("telegram")
            if (previous == null) workers.remove("delivery") else workers["delivery"] = previous
        }
    }

    @Test
    fun rejectsExternalBinding() {
        val env = mapOf("TELEGRAM_TOKEN" to "test", "TELEGRAM_CHAT_ID" to "7", "TELEGRAM_GATEWAY_SECRET" to secret)
        assertFailsWith<IllegalArgumentException> { AppConfig.parse(env) }
        assertEquals(secret, AppConfig.parse(env + ("HTTP_BIND_HOST" to "127.0.0.1")).telegram?.gatewaySecret)
        assertNull(AppConfig.parse(env - "TELEGRAM_GATEWAY_SECRET").telegram?.gatewaySecret)
    }

    @Test
    fun authenticatedForwardingCommitsExactlyOneReply() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        registerGateway(server, TelegramConfig("test", 7, secret))
        server.start()
        try {
            val url = URI.create("http://127.0.0.1:${server.address.port}/internal/telegram").toURL()
            val update = """{"update_id":10,"message":{"chat":{"type":"private","id":9},"from":{"id":9},"text":"/help"}}"""
            fun post(body: String, key: String = secret, deadline: Long = System.currentTimeMillis() + 4000): Int {
                val conn = url.openConnection() as HttpURLConnection
                conn.doOutput = true
                conn.readTimeout = 5000
                conn.setRequestProperty("Authorization", "Bearer $key")
                conn.setRequestProperty("X-Deadline-Ms", deadline.toString())
                return try {
                    conn.outputStream.use { it.write(body.toByteArray()) }
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            }
            assertEquals(403, post(update, "wrong"))
            assertEquals(504, post(update, deadline = 1))
            assertEquals(204, post(""))
            assertNotNull(workers["telegram"]?.lastSuccess)
            assertTrue(messages().isEmpty())
            repeat(2) { assertEquals(204, post(update)) }
            assertContains(messages().single(), "/feedback")
            val earlier = update.replace(":10,", ":8,").replace(":9}", ":6}")
            repeat(2) { assertEquals(204, post(earlier)) }
            assertEquals(2, messages().size)
        } finally {
            server.stop(0)
            workers.remove("telegram")
        }
    }

    @Test
    fun lateReplyRollsBackAlongWithReceipt() {
        assertFailsWith<SQLTimeoutException> {
            processUpdate(json.readTree("""{"update_id":11}"""), System.currentTimeMillis() + 200) {
                change("insert into messages(body) values ('late')")
                Thread.sleep(250)
            }
        }
        assertTrue(messages().isEmpty())
        assertTrue(transaction { rows("select 1 from gateway_receipts") { true }.isEmpty() })
    }
}
