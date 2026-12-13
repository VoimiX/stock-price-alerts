package tickerping

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.*
import tickerping.admin.registerDashboard
import tickerping.config.AdminConfig
import tickerping.http.json
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.transaction

class DashboardTest : PostgresTest() {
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
