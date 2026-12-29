package tickerping.admin

import com.github.benmanes.caffeine.cache.Caffeine
import com.sun.net.httpserver.HttpServer
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import tickerping.config.AdminConfig
import tickerping.health.healthReport
import tickerping.http.json
import tickerping.logging.log
import tickerping.persistence.rows
import tickerping.persistence.transaction

internal fun incidentSummary(path: Path = Path.of("/run/tickerping-report/incidents.json")): Map<String, Any>? {
    return try {
        val root = Files.newInputStream(path).use { json.readTree(it.readNBytes(16384)) }
        val items = root.required("items")
        if (!items.isArray) return null
        val gateway = root.get("gateway")?.let { g ->
            listOf("started", "open", "busy", "workers", "waiting", "capacity", "ordered", "rejected",
                "calls", "accepted", "elapsedMs", "since", "downtime").takeIf { keys ->
                keys.all { g.path(it).isNumber }
            }?.associateWith { g.path(it).numberValue() }
        }
        buildMap<String, Any> {
            if (gateway != null) put("gateway", gateway)
            putAll(mapOf("asOf" to root.required("asOf").asLong(), "items" to items.take(10).map {
            mapOf("id" to it.required("id").asLong(), "started" to it.required("started").asLong(),
                "recovered" to it.get("recovered")?.takeIf { value -> value.isNumber }?.asLong(),
                "reason" to it.required("reason").asText().take(80), "planned" to it.path("planned").asInt(),
                "sent" to it.required("sent").asLong())
        }))
        }
    } catch (_: java.io.IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun activityPage(query: String): Map<String, Any>? {
    val args = Regex("activity=(7|14|30)(?:&before=([1-9][0-9]*))?").matchEntire(query) ?: return null
    val before = args.groups[2]?.let { it.value.toLongOrNull() ?: return null } ?: Long.MAX_VALUE
    val from = LocalDate.now(ZoneId.of("Europe/Moscow")).minusDays(args.groupValues[1].toLong() - 1)
    return transaction {
        isReadOnly = true
        val entries = rows("""select id, telegram_id, update_id, event_at, recorded_at, action
            from user_activity where id < ? and event_at >= (?::date::timestamp at time zone 'Europe/Moscow')
            order by id desc limit 8""", before, from) {
            mapOf("id" to it.getString("id"), "user" to it.getString("telegram_id"),
                "update" to it.getString("update_id"), "action" to it.getString("action"),
                "event" to it.getTimestamp("event_at").time, "recorded" to it.getTimestamp("recorded_at").time)
        }
        mapOf("items" to entries.take(7), "more" to (entries.size > 7))
    }
}

internal fun dashboardData(): Map<String, Any?> {
    val health = healthReport()
    val today = LocalDate.now(ZoneId.of("Europe/Moscow"))
    val first = today.minusDays(29)
    return transaction {
        isReadOnly = true
        createStatement().use { it.execute("set local statement_timeout = '2s'") }
        val users = rows("""select count(*), count(*) filter(where is_blocked),
            count(*) filter(where last_active_at >= now()-interval '24 hours'),
            (select count(*) from feedback where reply_message_id is null),
            (select count(distinct symbol) from watches) from bot_users""") {
            mapOf("total" to it.getLong(1), "blocked" to it.getLong(2), "active" to it.getLong(3),
                "feedback" to it.getLong(4), "tracked" to it.getLong(5))
        }.single()
        val days = (0L..29L).associate { first.plusDays(it).toString() to mutableMapOf<String, Long>() }
        for ((table, column, metric) in listOf(Triple("bot_users", "created_at", "users"),
            Triple("failed_updates", "failed_at", "failed"))) {
            rows("""select ($column at time zone 'Europe/Moscow')::date, count(*) from $table
                where $column >= (?::date::timestamp at time zone 'Europe/Moscow') group by 1""", first) {
                days[it.getString(1)]?.put(metric, it.getLong(2))
            }
        }
        val errors = rows("select day,outcome,total from delivery_daily where day between ? and ?", first, today) {
            val day = it.getString(1)
            val outcome = it.getString(2)
            val total = it.getLong(3)
            val bucket = days.getValue(day)
            if (outcome == "alert" || outcome == "top" || outcome == "other") {
                bucket[outcome] = total
                null
            } else {
                bucket.merge("errors", total, Long::plus)
                mapOf("date" to day, "reason" to outcome, "total" to total)
            }
        }.filterNotNull()
        mapOf("incidents" to incidentSummary(), "health" to health, "users" to users, "errors" to errors, "days" to days,
            "since" to rows("select min(day) from delivery_daily") { it.getString(1) }.single())
    }
}

// Shared across HTML, assets and API. Successful asset loads never consume the failure budget.
internal class LoginBudget {
    private var tokens = 21.0
    private var last = System.nanoTime()

    @Synchronized
    fun check(now: Long, valid: () -> Boolean): Int {
        tokens = minOf(21.0, tokens + (now - last).coerceAtLeast(0) / 200_000_000.0)
        last = maxOf(now, last)
        if (tokens < 1) return 429
        if (valid()) return 200
        tokens--
        return 401
    }
}

internal fun registerDashboard(server: HttpServer, admin: AdminConfig) {
    val failures = Caffeine.newBuilder().maximumSize(4096).expireAfterAccess(java.time.Duration.ofMinutes(1))
        .build<java.net.InetAddress, LoginBudget>()
    val auth = Base64.getEncoder().encodeToString("${admin.user}:${admin.password}".toByteArray()).toByteArray()
    val files = mapOf("index.html" to "text/html", "app.js" to "text/javascript", "app.css" to "text/css")
    server.createContext("/admin") { exchange ->
        exchange.use { ex ->
            fun status(code: Int) {
                if (code == 400) ex.responseHeaders.set("X-TP-Reason", "invalid_query")
                if (code == 503) ex.responseHeaders.set("X-TP-Reason", "dashboard_failed")
                ex.sendResponseHeaders(code, -1)
            }
            ex.responseHeaders.apply {
                set("Cache-Control", "no-store")
                set("X-Content-Type-Options", "nosniff")
                set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'")
                set("Referrer-Policy", "no-referrer")
            }
            val header = ex.requestHeaders.getFirst("Authorization").orEmpty()
            val ip = forwardedAddress(ex) ?: ex.remoteAddress.address
            // nginx replaces this header on every admin route, including the ban endpoint.
            val proof = ex.requestHeaders["X-TP-Cert-Proof"]?.singleOrNull()
            val certified = admin.certificateProof != null && proof != null &&
                ex.remoteAddress.address.isLoopbackAddress &&
                MessageDigest.isEqual(admin.certificateProof.toByteArray(), proof.toByteArray())
            val result = if (certified) 200 else if (header.isBlank()) 401 else failures.get(ip) { LoginBudget() }.check(System.nanoTime()) {
                header.startsWith("Basic ", true) && MessageDigest.isEqual(auth, header.drop(6).toByteArray())
            }
            if (result == 429) return@use status(429)
            if (result == 401) {
                recordFailedLogin(ex, header)
                ex.responseHeaders.set("WWW-Authenticate", "Basic realm=\"TickerPing\", charset=\"UTF-8\"")
                return@use status(401)
            }
            val path = ex.requestURI.rawPath
            val ban = path == "/admin/api/security/ban"
            if (ex.requestMethod != (if (ban) "POST" else "GET")) return@use status(405)
            if (ban && (ex.requestHeaders.getFirst("Sec-Fetch-Site") != "same-origin" ||
                    ex.requestHeaders.getFirst("X-Ban-IPs").isNullOrBlank())) return@use status(403)
            val data = if (ban || path in setOf("/admin/api/stats", "/admin/api/login-failures", "/admin/api/security")) {
                ex.responseHeaders.set("Content-Type", "application/json")
                try {
                    val query = ex.requestURI.rawQuery
                    val data = if (path == "/admin/api/security" && query == "ssh=1") {
                        val report = Path.of("/run/tickerping-ssh/report.json")
                        if (!Files.isReadable(report)) return@use status(503)
                        Files.newInputStream(report).use { json.readTree(it.readNBytes(262144)) }
                    } else if (ban || path == "/admin/api/security") {
                        val errors = query?.startsWith("errorsPage=") == true
                        val blocked = query?.startsWith("blockedPage=") == true
                        val page = if (query == null) 1 else query.takeIf { errors || blocked || it.startsWith("page=") }
                            ?.substringAfter('=')?.toIntOrNull()?.takeIf { it > 0 } ?: return@use status(400)
                        if (ban && (errors || blocked)) return@use status(400)
                        val activity = httpsActivity(page, errors, if (blocked) liveBlocks() else null)
                        val selected = if (ban) ex.requestHeaders.getFirst("X-Ban-IPs").split(",") else null
                        if (ban && activity["page"] != page) return@use status(409)
                        val result = if (errors || blocked) activity else
                            webBans(activity, ex.requestHeaders.getFirst("X-Real-IP"), selected) ?: return@use status(409)
                        withTopBlocks(result)
                    } else if (path == "/admin/api/login-failures") {
                        val before = if (query == null) Long.MAX_VALUE else
                            query.takeIf { it.startsWith("before=") }?.substringAfter('=')?.toLongOrNull()
                                ?.takeIf { it > 0 } ?: return@use status(400)
                        failedLogins(before)
                    } else if (query?.startsWith("activity=") == true)
                        activityPage(query) ?: return@use status(400)
                    else if (query?.startsWith("history=") == true)
                        tickerping.health.metricHistory(query.substringAfter('=')) ?: return@use status(400)
                    else if (query?.startsWith("traffic=") == true)
                        networkHistory(query.substringAfter('=')) ?: return@use status(400)
                    else dashboardData()
                    json.writeValueAsBytes(data)
                } catch (e: Exception) {
                    log.warn("Ошибка загрузки статистики админки", e)
                    return@use status(503)
                }
            } else {
                val file = if (path == "/admin" || path == "/admin/") "index.html" else path.removePrefix("/admin/")
                val type = files[file] ?: if (file.matches(Regex("flags/[a-z]{2}[.]svg"))) "image/svg+xml"
                    else return@use status(404)
                ex.responseHeaders.set("Content-Type", "$type; charset=utf-8")
                AdminConfig::class.java.getResourceAsStream("/admin/$file")?.use { it.readBytes() }
                    ?: return@use status(404)
            }
            if (path.startsWith("/admin/flags/") && ex.responseHeaders.getFirst("Content-Type").startsWith("image/svg+xml")) {
                ex.responseHeaders.set("Cache-Control", "private, max-age=2592000")
            }
            ex.sendResponseHeaders(200, data.size.toLong())
            ex.responseBody.write(data)
        }
    }.filters.add(tickerping.health.ApiTiming)
}
