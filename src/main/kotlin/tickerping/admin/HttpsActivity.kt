package tickerping.admin

import com.github.benmanes.caffeine.cache.Caffeine
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

private val cache = Caffeine.newBuilder().maximumSize(1).expireAfterWrite(Duration.ofMinutes(1))
    .build<Path, Map<String, Any>>()
private val probes = setOf("env", "vcs", "wordpress", "tools", "system", "router", "adminScan", "vulnerability")
private fun List<String>.isHttp() = getOrNull(5) == "v2http"
private fun List<String>.hasDetails() = isHttp() || getOrNull(5) == "v2"
private val countryPattern = Regex("[A-Z]{2}")
private val ipPattern = Regex("[0-9a-fA-F:.]{2,45}")

private const val PAGE_SIZE = 7

internal fun httpsActivity(page: Int, serverErrors: Boolean, blocks: BlockIndex? = null,
    directory: Path = Path.of("/var/log/tickerping-https")): Map<String, Any> {
    require(!serverErrors || blocks == null)
    val summary = if (blocks == null) cache.get(directory) { readActivity(it, Instant.now().epochSecond) }
        else readActivity(directory, Instant.now().epochSecond, blocks = blocks)
    if (summary["available"] != true) return summary
    val countKey = if (serverErrors) "errors" else "matching"
    val rowsKey = if (serverErrors) "serverRecent" else "recent"
    val count = summary[countKey] as Int
    val pages = maxOf(1, (count + PAGE_SIZE - 1) / PAGE_SIZE)
    val selected = minOf(page, pages)
    val details = if (selected == 1) summary else {
        val end = count - (selected - 1) * PAGE_SIZE
        readActivity(directory, summary["asOf"] as Long, end, blocks)
    }
    if (details[countKey] != count) {
        cache.invalidate(directory)
        return httpsActivity(1, serverErrors, blocks, directory)
    }
    val result = (summary - "serverRecent") + mapOf("page" to selected, "pages" to pages,
        "recent" to details.getValue(rowsKey))
    if (blocks == null) return result
    val ips = (result.getValue("recent") as List<*>).map { (it as Map<*, *>)["ip"] as String }.distinct()
    val automatic = ips.associateWith { requireNotNull(blocks.reason(it)) }.filterValues { it != "manual" }
    return result + ("bans" to mapOf("blocked" to ips, "eligible" to emptyList<String>(),
        "automatic" to automatic.keys, "automaticReasons" to automatic.values))
}

private val safeBody = Regex("page=[0-9]{1,6}|history=(1h|6h|24h|7d|30d)")

private fun requestDetails(fields: List<String>, ts: Long, country: String, status: Int): Map<String, Any> {
    val extended = fields.hasDetails()
    val base = if (extended) 10 else 5
    fun field(index: Int) = fields.getOrNull(index)?.takeUnless { it == "-" }.orEmpty()
    val method = field(base)
    val path = field(base + 1).takeIf { it.startsWith('/') }?.substringBefore('?').orEmpty()
    val keys = fields.getOrNull(base + 2)
    val category = when {
        status >= 500 -> "server"
        fields[4] == "adminScan" || (fields[4] == "other" &&
            path.equals("/static/admin/javascript/hetong.js", ignoreCase = true)) -> "adminScan"
        status == 400 -> "badRequest"
        status == 401 -> "auth"
        status == 403 -> "forbidden"
        fields[4] in probes -> fields[4]
        status == 429 -> "rate"
        else -> "http"
    }
    val result = mutableMapOf<String, Any>(
        "protocol" to if (fields.isHttp()) "HTTP" else "HTTPS",
        "ts" to ts, "ip" to fields[1], "country" to country, "status" to status, "kind" to category,
        "method" to method, "path" to path, "request" to listOf(method, path).filter { it.isNotBlank() }.joinToString(" "),
        "parameters" to when (keys) {
            null, "!", "-" -> emptyList<String>()
            else -> keys.split(',').filter { it.isNotBlank() && '=' !in it }.take(8)
        },
        "parametersKnown" to (keys != null && keys != "!"),
        "userAgent" to field(base + 3)
    )
    if (extended) {
        field(6).toBigDecimalOrNull()?.let { result["durationMs"] = it.movePointRight(3).toLong() }
        field(7).toLongOrNull()?.let { result["bodyBytes"] = it }
        val body = field(8)
        result["body"] = when {
            body.isEmpty() || body == "binary" || safeBody.matches(body) -> body
            body.startsWith("b:") && body.length <= 2734 -> runCatching {
                val bytes = java.util.Base64.getDecoder().decode(body.drop(2))
                require(bytes.size <= 2048)
                bytes.decodeToString(throwOnInvalidSequence = true)
            }.getOrDefault("hidden")
            else -> "hidden"
        }
        result["reason"] = field(9).substringBefore(':').takeUnless { it == "-" }.orEmpty()
        result["requestId"] = field(9).substringAfter(':', "")
    }
    return result
}

// Match only the request IDs on the two visible pages, including after rotation.
internal fun withReasons(directory: Path, rows: List<Map<String, Any>>): List<Map<String, Any>> {
    val ids = rows.mapNotNull { it["requestId"] as? String }.filter { it.length == 32 }.toSet()
    if (ids.isEmpty()) return rows
    val reasons = mutableMapOf<String, String>()
    for (number in 0..4) {
        val path = directory.resolve(if (number == 0) "info.log" else "info.log.$number")
        try {
            if (Files.isReadable(path)) Files.newBufferedReader(path).useLines { lines ->
                for (line in lines) {
                    val fields = line.split(' ', limit = 3)
                    if (fields.size == 3 && fields[1] in ids) reasons[fields[1]] = fields[2]
                }
            }
        } catch (_: java.io.IOException) {
            // Diagnostics may rotate or be offline; keep the access report available.
        }
        if (reasons.size == ids.size) break
    }
    return rows.map { row ->
        val reason = reasons[row["requestId"]]
        if (reason != null && row["reason"] == "") row + ("reason" to reason) else row
    }
}

private class Source(val country: String) {
    var count = 0
}

internal fun readActivity(directory: Path, now: Long, end: Int = Int.MAX_VALUE, blocks: BlockIndex? = null): Map<String, Any> {
    val active = directory.resolve("access.log")
    if (!Files.isReadable(active)) return mapOf("available" to false)
    val started = directory.resolve("started").takeIf { Files.isReadable(it) }?.let {
        Files.readString(it).trim().toLongOrNull()
    }
    val start = now - 86400
    val hourly = IntArray(24)
    val flagged = IntArray(24)
    val sources = mutableMapOf<String, Source>()
    val operators = mutableSetOf<String>()
    val countries = mutableMapOf<String, Int>()
    val recent = ArrayDeque<Map<String, Any>>()
    val serverRecent = ArrayDeque<Map<String, Any>>()
    var bytes = 0L
    var first = now
    var matching = 0
    var errors = 0
    var authChallenges = 0
    var limited = false
    val files = (4 downTo 1).map { directory.resolve("access.log.$it") }.filter { Files.exists(it) } + listOf(active)
    // Open all files before scanning, so a rename during the scan does not shift the archives.
    val readers = mutableListOf<java.io.BufferedReader>()
    try {
        for (file in files) {
            bytes += Files.size(file)
            readers.add(Files.newBufferedReader(file))
        }
        for (reader in readers) reader.forEachLine { line ->
            val basic = line.split(' ', limit = 9)
            val fields = if (basic.hasDetails()) line.split(' ', limit = 14) else basic
            if (fields.size < 5) return@forEachLine
            val ts = fields[0].substringBefore('.').toLongOrNull() ?: return@forEachLine
            if (ts > now) return@forEachLine
            first = minOf(first, ts)
            if (ts <= start) return@forEachLine
            val ip = fields[1]
            if (!ipPattern.matches(ip)) return@forEachLine
            val country = fields[2].takeIf(countryPattern::matches).orEmpty()
            val status = fields[3].toIntOrNull() ?: return@forEachLine
            val kind = fields[4]
            if (kind == "admin" && status in 200..299) operators.add(ip)
            val bucket = ((ts - start - 1) / 3600).toInt()
            hourly[bucket]++
            countries.merge(country, 1, Int::plus)
            // Bound heap usage during bursts of requests from distinct addresses.
            if (sources.size < 50000 || ip in sources) sources.getOrPut(ip) { Source(country) }.count++
            else limited = true
            val serverError = status in 500..599
            // nginx emits only five fields for an admin 401 without Authorization.
            if (status == 401 && kind == "admin" && fields.size == 5) authChallenges++
            val failedLogin = status == 401 && fields.hasDetails()
            if (fields.isHttp() || serverError || failedLogin || status == 400 || status == 403 || status == 429 || kind in probes) {
                val index = if (serverError) ++errors else {
                    flagged[bucket]++
                    if (blocks != null && blocks.reason(ip) == null) return@forEachLine
                    ++matching
                }
                if (index > end || (end != Int.MAX_VALUE && index <= end - PAGE_SIZE)) return@forEachLine
                val rows = if (serverError) serverRecent else recent
                if (rows.size == PAGE_SIZE) rows.removeFirst()
                rows.addLast(requestDetails(fields, ts, country, status))
            }
        }
    } finally {
        readers.forEach { it.close() }
    }
    val reasons = directory.resolveSibling("tickerping-reasons")
    val rotated = files.size == 5 && first > start
    val since = maxOf(start, if (rotated) first else started ?: first)
    return mapOf("available" to true, "asOf" to now, "since" to since, "rotated" to rotated,
        "page" to 1, "pages" to maxOf(1, (matching + PAGE_SIZE - 1) / PAGE_SIZE), "matching" to matching,
        "bytes" to bytes, "files" to files.size, "total" to hourly.sum(), "flagged" to flagged.sum(),
        "serverRecent" to withReasons(reasons, serverRecent.reversed()),
        "authChallenges" to authChallenges,
        "unique" to sources.size, "limited" to limited, "errors" to errors, "recent" to withReasons(reasons, recent.reversed()).map {
            it + ("operator" to (it["ip"] in operators))
        },
        "hours" to hourly.indices.map { mapOf("ts" to start + it * 3600, "total" to hourly[it], "flagged" to flagged[it]) },
        "ips" to sources.entries.sortedByDescending { it.value.count }.take(10).map {
            mapOf("ip" to it.key, "country" to it.value.country, "count" to it.value.count)
        },
        "countries" to countries.entries.sortedByDescending { it.value }.take(10).map {
            mapOf("country" to it.key, "count" to it.value)
        })
}
