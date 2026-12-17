package tickerping.admin

import com.github.benmanes.caffeine.cache.Caffeine
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

private val cache = Caffeine.newBuilder().maximumSize(1).expireAfterWrite(Duration.ofMinutes(1))
    .build<Path, Map<String, Any>>()
private val probes = setOf("env", "vcs", "wordpress", "tools", "system")
private val countryPattern = Regex("[A-Z]{2}")
private val ipPattern = Regex("[0-9a-fA-F:.]{2,45}")

private const val PAGE_SIZE = 7

internal fun httpsActivity(page: Int): Map<String, Any> {
    val directory = Path.of("/var/log/tickerping-https")
    val summary = cache.get(directory) { readActivity(it, Instant.now().epochSecond) }
    if (page == 1 || summary["available"] != true) return summary
    val last = summary["pages"] as Int
    if (last == 1) return summary
    val selected = minOf(page, last)
    val end = (summary["flagged"] as Int) - (selected - 1) * PAGE_SIZE
    val details = readActivity(directory, summary["asOf"] as Long, end)
    if (details["flagged"] != summary["flagged"]) {
        // Rotation removed part of the window. Restart on a consistent first page.
        cache.invalidate(directory)
        return httpsActivity(1)
    }
    return summary + mapOf("page" to selected, "recent" to details.getValue("recent"))
}

private class Source(val country: String) {
    var count = 0
}

internal fun readActivity(directory: Path, now: Long, end: Int = Int.MAX_VALUE): Map<String, Any> {
    val active = directory.resolve("access.log")
    if (!Files.isReadable(active)) return mapOf("available" to false)
    val started = directory.resolve("started").takeIf { Files.isReadable(it) }?.let {
        Files.readString(it).trim().toLongOrNull()
    }
    val start = now - 86400
    val hourly = IntArray(24)
    val flagged = IntArray(24)
    val sources = mutableMapOf<String, Source>()
    val countries = mutableMapOf<String, Int>()
    val recent = ArrayDeque<Map<String, Any>>()
    var bytes = 0L
    var first = now
    var errors = 0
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
            val fields = line.split(' ', limit = 9)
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
            val bucket = ((ts - start - 1) / 3600).toInt()
            hourly[bucket]++
            countries.merge(country, 1, Int::plus)
            // Bound heap usage during bursts of requests from distinct addresses.
            if (sources.size < 50000 || ip in sources) sources.getOrPut(ip) { Source(country) }.count++
            else limited = true
            if (status >= 500) errors++
            if (kind in probes || status == 400 || status == 429) {
                flagged[bucket]++
                val index = flagged.sum()
                if (index > end || (end != Int.MAX_VALUE && index <= end - PAGE_SIZE)) return@forEachLine
                if (recent.size == PAGE_SIZE) recent.removeFirst()
                val method = fields.getOrNull(5).orEmpty().takeIf { it != "-" }.orEmpty()
                val path = fields.getOrNull(6)?.takeIf { it.startsWith('/') }?.substringBefore('?').orEmpty()
                val keys = fields.getOrNull(7)
                val category = when {
                    status == 400 -> "badRequest"
                    kind in probes -> kind
                    else -> "rate"
                }
                recent.addLast(mapOf("ts" to ts, "ip" to ip, "country" to country, "status" to status,
                    "method" to method, "path" to path, "request" to listOf(method, path).filter { it.isNotBlank() }.joinToString(" "),
                    "parameters" to when (keys) {
                        null, "!" -> null
                        "-" -> emptyList<String>()
                        else -> keys.split(',').filter { it.isNotBlank() && '=' !in it }.take(8)
                    }.orEmpty(),
                    "parametersKnown" to (keys != null && keys != "!"),
                    "userAgent" to fields.getOrNull(8)?.takeUnless { it == "-" }.orEmpty(),
                    "kind" to category))
            }
        }
    } finally {
        readers.forEach { it.close() }
    }
    val rotated = files.size == 5 && first > start
    val since = maxOf(start, if (rotated) first else started ?: first)
    return mapOf("available" to true, "asOf" to now, "since" to since, "rotated" to rotated,
        "page" to 1, "pages" to maxOf(1, (flagged.sum() + PAGE_SIZE - 1) / PAGE_SIZE),
        "bytes" to bytes, "files" to files.size, "total" to hourly.sum(), "flagged" to flagged.sum(),
        "unique" to sources.size, "limited" to limited, "errors" to errors, "recent" to recent.reversed(),
        "hours" to hourly.indices.map { mapOf("ts" to start + it * 3600, "total" to hourly[it], "flagged" to flagged[it]) },
        "ips" to sources.entries.sortedByDescending { it.value.count }.take(10).map {
            mapOf("ip" to it.key, "country" to it.value.country, "count" to it.value.count)
        },
        "countries" to countries.entries.sortedByDescending { it.value }.take(10).map {
            mapOf("country" to it.key, "count" to it.value)
        })
}
