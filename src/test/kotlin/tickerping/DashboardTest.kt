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
    @Test fun certificateOrPassword() {
        val proof = "a".repeat(64)
        for (configured in listOf(null, proof)) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            registerDashboard(server, AdminConfig("test", "test", configured))
            server.start()
            try {
                val client = HttpClient.newHttpClient()
                fun request(vararg values: String, basic: Boolean = false, ban: Boolean = false): Int {
                    val path = if (ban) "api/security/ban" else "api/security"
                    val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/admin/$path"))
                    for (value in values) req.header("X-TP-Cert-Proof", value)
                    if (basic) req.header("Authorization", "Basic dGVzdDp0ZXN0")
                    if (ban) req.POST(HttpRequest.BodyPublishers.noBody())
                    return client.send(req.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
                }
                assertEquals(401, request())
                assertEquals(401, request("SUCCESS"))
                assertEquals(401, request("b".repeat(64)))
                assertEquals(401, request(proof, proof))
                assertEquals(200, request(basic = true))
                assertEquals(if (configured == null) 401 else 200, request(proof))
                assertEquals(if (configured == null) 401 else 403, request(proof, ban = true))
            } finally {
                server.stop(0)
            }
        }
    }

    @Test fun trafficUsesMoscowDaysAndLeavesGapsEmpty() {
        val midnight = java.time.Instant.parse("2026-12-21T21:00:00Z").epochSecond
        transaction {
            change("delete from network_hourly")
            change("""insert into network_hourly values
                (?, '{"rx":30,"country_RU":1}', ?),
                (?, '{"rx":20,"country_RU":3}', ?),
                (?, '{"rx":10,"country_US":2}', ?)""",
                midnight - 3600, midnight, midnight, midnight, midnight + 3600, midnight + 3900)
        }
        fun report(period: String) = json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
            tickerping.admin.networkHistory(period, midnight + 4200))
        val days = report("7d")
        assertEquals(7, days["points"].size())
        assertFalse(days["points"][4].has("rx"))
        assertEquals(30, days["points"][5]["rx"].asInt())
        assertEquals(30, days["points"][6]["rx"].asInt())
        assertEquals(4, days["countries"]["RU"].asInt())
        assertEquals(20, report("24h")["points"][23]["rx"].asInt())
        assertEquals(30, report("30d")["points"].size())
        assertNull(tickerping.admin.networkHistory("bogus"))
    }

    @Test fun loginBudgetOnlyChargesFailures() {
        val budget = tickerping.admin.LoginBudget()
        val now = System.nanoTime()
        repeat(150) { assertEquals(200, budget.check(now) { true }) }
        repeat(21) { assertEquals(401, budget.check(now) { false }) }
        assertEquals(429, budget.check(now) { fail("must not check another password") })
        assertEquals(401, budget.check(now + 200_000_000L) { false })
    }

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
    fun failedLoginsArePrivateAndExcludeChallengesAndPasswords() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        registerDashboard(server, AdminConfig("test", "test"))
        server.start()
        try {
            val client = HttpClient.newHttpClient()
            fun get(path: String, credentials: String? = "test:test"): HttpResponse<String> {
                val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.address.port}/admin/$path"))
                    .header("X-Real-IP", "2001:db8::1").header("X-Geo-Country", "NL")
                if (credentials != null) req.header("Authorization", "Basic " +
                    java.util.Base64.getEncoder().encodeToString(credentials.toByteArray()))
                return client.send(req.build(), HttpResponse.BodyHandlers.ofString())
            }
            fun cache(response: HttpResponse<String>) = response.headers().firstValue("Cache-Control").get()
            assertEquals("no-store", cache(get("flags/de.svg", null)))
            assertEquals("no-store", cache(get("api/security")))
            assertEquals("no-store", cache(get("flags/xx-missing.svg")))
            val flag = get("flags/de.svg")
            assertEquals(200, flag.statusCode())
            assertEquals("private, max-age=2592000", cache(flag))
            val path = "api/login-failures"
            assertEquals(401, get(path, null).statusCode())
            assertEquals(401, get("api/security", null).statusCode())
            assertEquals(401, get("api/security?ssh=1", null).statusCode())
            assertEquals(400, get("api/security?ssh=2").statusCode())
            assertEquals(200, get("api/security").statusCode())
            assertEquals(200, get("api/security?errorsPage=2").statusCode())
            assertEquals(400, get("api/security?errorsPage=-1").statusCode())
            assertEquals("invalid_query", get("api/security?page=0").headers().firstValue("X-TP-Reason").get())
            assertEquals(400, get("api/security?page=0").statusCode())
            assertEquals(400, get("api/security?page=bad").statusCode())
            assertEquals(0, json.readTree(get(path).body())["items"].size())
            assertEquals(401, get("", "Иван:secret:extra").statusCode())
            val report = get(path)
            assertEquals(200, report.statusCode())
            assertFalse(report.body().contains("secret"))
            val item = json.readTree(report.body())["items"].single()
            assertEquals(12, item["length"].asInt())
            assertEquals(1, item["ipTotal"].asInt())
            assertEquals(1, item["loginTotal"].asInt())
            assertEquals("Иван", item["login"].asText())
            assertEquals("NL", item["country"].asText())
            assertEquals("2001:db8::1", item["ip"].asText())
            assertFalse(get("api/stats").body().contains("Иван"))
            assertEquals(400, get("$path?before=-1").statusCode())
            transaction {
                change("insert into admin_login_failures(ip) select '127.0.0.1'::inet from generate_series(1,15)")
                change("insert into admin_login_failures(ip,attempted_at) values ('127.0.0.1',now()-interval '31 days')")
            }
            val page = json.readTree(get(path).body())
            assertTrue(page["more"].asBoolean())
            val cursor = page["items"].last()["id"].asLong()
            val next = json.readTree(get("$path?before=$cursor").body())
            assertEquals(item, next["items"].single())
            assertFalse(next["more"].asBoolean())
        } finally {
            server.stop(0)
        }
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
            val activity = "api/stats?activity=7"
            assertEquals(401, get(activity).statusCode())
            fun page(path: String) = get(path, "dGVzdDp0ZXN0")
            assertEquals(400, page("api/stats?activity=40").statusCode())
            assertEquals(400, page("$activity&before=-1").statusCode())
            assertEquals(0, json.readTree(page(activity).body())["items"].size())
            transaction {
                change("""insert into user_activity(telegram_id,update_id,event_at,action)
                    select 17,i,now(),'/help' from generate_series(1,8) i""")
                change("insert into user_activity(telegram_id,event_at,action) values(17,now()-interval '10 days','message')")
            }
            val first = json.readTree(page(activity).body())
            assertEquals(7, first["items"].size())
            assertTrue(first["more"].asBoolean())
            assertFalse(first.toString().contains("private"))
            val cursor = first["items"].last()["id"].asText()
            val next = json.readTree(page("$activity&before=$cursor").body())
            assertEquals("1", next["items"].single()["update"].asText())
            assertFalse(next["more"].asBoolean())
            assertEquals("message", json.readTree(page("api/stats?activity=14").body())["items"].first()["action"].asText())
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
