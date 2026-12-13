package tickerping

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.*
import tickerping.admin.dashboardData
import tickerping.admin.registerDashboard
import tickerping.telegram.handleMessage
import tickerping.config.AdminConfig
import tickerping.http.json
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.transaction

class DashboardTest : PostgresTest() {
    @Test
    fun rankingRepliesAreCountedOnceAfterSuccessfulDelivery() {
        for (command in listOf("/top", "/top_week", "/top_month", "/top", "/help", "/top_fake")) {
            val message = json.readTree("""{"chat":{"id":17,"type":"private"},"from":{"id":17},"text":"$command"}""")
            transaction { handleMessage(message, 99) }
        }
        deliverNext { throw java.net.SocketTimeoutException() }
        repeat(5) { deliverNext { } }
        fun total(key: String) = json.readTree(json.writeValueAsBytes(dashboardData()))["days"].sumOf { it.path(key).asInt() }
        assertEquals(3, total("top"))
        assertEquals(2, total("other"))
        assertEquals(1, total("errors"))
        transaction { change("update message_delivery set next_attempt_at=now()") }
        deliverNext { }
        assertEquals(4, total("top"))
        assertTrue(messages().isEmpty())
    }

    @Test
    fun protectedStatsCountAttemptsWithoutPersonalData() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        registerDashboard(server, AdminConfig("test", "test"))
        server.start()
        try {
            val client = HttpClient.newHttpClient()
            fun get(path: String, key: String = "") = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/admin/$path"))
                    .header("Authorization", "Basic $key").build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(401, get("").statusCode())
            assertEquals(401, get("app.js").statusCode())
            assertEquals(401, get("api/stats", "wrong").statusCode())
            transaction {
                change("insert into messages(body) values ('private message'), ('private message')")
                change("insert into bot_users(telegram_id,username,created_at,last_active_at) values(17,'private name',now(),now())")
            }
            deliverNext { throw java.net.SocketTimeoutException() }
            deliverNext { }
            val result = get("api/stats", "dGVzdDp0ZXN0")
            assertEquals(200, result.statusCode())
            assertFalse(result.body().contains("private"))
            val data = json.readTree(result.body())
            assertEquals(30, data["days"].size())
            assertEquals(1, data["users"]["total"].asInt())
            assertEquals(1, data["days"].sumOf { it.path("other").asInt() })
            assertEquals(1, data["days"].sumOf { it.path("users").asInt() })
            assertEquals(1, data["days"].sumOf { it.path("errors").asInt() })
            assertEquals("SocketTimeoutException", data["errors"][0]["reason"].asText())
        } finally {
            server.stop(0)
        }
    }
}
