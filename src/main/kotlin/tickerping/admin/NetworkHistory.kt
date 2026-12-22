package tickerping.admin

import java.time.Instant
import java.time.ZoneId
import tickerping.http.json
import tickerping.persistence.rows
import tickerping.persistence.transaction

internal fun networkHistory(period: String, now: Long = Instant.now().epochSecond): Map<String, Any>? {
    val count = when (period) {
        "24h" -> 24
        "7d" -> 7
        "30d" -> 30
        else -> return null
    }
    val hourly = period == "24h"
    val step = if (hourly) 3600L else 86400L
    val zone = ZoneId.of("Europe/Moscow")
    val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate().atStartOfDay(zone).toEpochSecond()
    // Show completed hours for 24h and calendar days including today for longer periods.
    val end = if (hourly) now / step * step else today + step
    val from = end - count * step
    val points = List(count) { mutableMapOf("ts" to from + it * step) }
    val countries = mutableMapOf<String, Long>()
    var updated = 0L
    transaction {
        isReadOnly = true
        rows("select ts, metrics, sampled_at from network_hourly where ts >= ? and ts <= ?", from, now) {
            updated = maxOf(updated, it.getLong(3))
            val ts = it.getLong(1)
            if (ts < end) {
                val point = points[((ts - from) / step).toInt()]
                json.readTree(it.getString(2)).fields().forEachRemaining { (name, value) ->
                    if (name.startsWith("country_")) countries.merge(name.removePrefix("country_"), value.asLong(), Long::plus)
                    else point.merge(name, value.asLong(), Long::plus)
                }
            }
        }
    }
    return mapOf("points" to points, "countries" to countries, "updated" to updated,
        "from" to from, "until" to minOf(now, end))
}
