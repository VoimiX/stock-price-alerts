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

internal fun httpsActivity(): Map<String, Any> =
    cache.get(Path.of("/var/log/tickerping-https")) { readActivity(it, Instant.now().epochSecond) }

private class Source(val country: String) {
    var count = 0
}

internal fun readActivity(directory: Path, now: Long): Map<String, Any> {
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
            val fields = line.split(' ', limit = 7)
            if (fields.size != 5 && fields.size != 7) return@forEachLine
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
            if (kind in probes || status == 429) {
                flagged[bucket]++
                if (recent.size == 10) recent.removeFirst()
                recent.addLast(mapOf("ts" to ts, "ip" to ip, "country" to country, "status" to status,
                    "request" to if (fields.size == 7 && fields[6].startsWith('/'))
                        fields[5] + " " + fields[6].substringBefore('?') else "",
                    "kind" to if (kind in probes) kind else "rate"))
            }
        }
    } finally {
        readers.forEach { it.close() }
    }
    val rotated = files.size == 5 && first > start
    val since = maxOf(start, if (rotated) first else started ?: first)
    return mapOf("available" to true, "asOf" to now, "since" to since, "rotated" to rotated,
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
