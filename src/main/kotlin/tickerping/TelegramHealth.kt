package tickerping

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val storageTime = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Moscow"))
private fun Long.megabytes() = "%.2f МБ".format(Locale.ROOT, this / 1_000_000.0).replace('.', ',')

private fun Any?.percent(): String =
    if (this is Number) toString().replace('.', ',') + "%" else "нет данных"

private fun Any?.memory(): String =
    if (this is Number) "${toLong() / 1_000_000} МБ" else "нет данных"

private fun memoryShare(part: Any?, total: Any?): String {
    val amounts = "${part.memory()} из ${total.memory()}"
    if (part !is Number || total !is Number || total.toLong() <= 0) return amounts
    val percentage = kotlin.math.round(part.toDouble() * 1000 / total.toDouble()) / 10
    return "$amounts (${percentage.percent()})"
}

internal fun formatHealth(report: Map<String, Any?>): String = buildString {
    val uptime = Duration.ofSeconds(report["uptimeSeconds"] as Long)
    appendLine("TickerPing · ${report["status"]}")
    appendLine("В работе ${uptime.toDays()} д ${uptime.toHoursPart()} ч ${uptime.toMinutesPart()} мин ${uptime.toSecondsPart()} с")
    appendLine()
    val db = report["database"] as Map<*, *>
    val latency = db["checkMs"]?.let { " · $it мс" }.orEmpty()
    appendLine("PostgreSQL · ${db["status"]}$latency")
    val markets = report["markets"] as? Map<*, *>
    val tasks = report["workers"] as Map<*, *>
    for ((key, value) in tasks) {
        val name = key.toString()
        val task = value as Map<*, *>
        val label = when (name) {
            "telegram" -> "Telegram"
            "delivery" -> "Dispatcher"
            else -> name.removePrefix("prices-")
        }
        val market = markets?.get(label) as? Map<*, *>
        appendLine("$label · ${market?.get("status") ?: task["status"]}")
    }
    appendLine()
    val storage = db["storage"] as? DatabaseStorage
    if (storage != null) {
        appendLine("База данных на ${storageTime.format(Instant.parse(storage.measuredAt))} МСК")
        appendLine("Размер БД · ${storage.sizeBytes.megabytes()}")
        appendLine("Данные котировок · ${storage.pricesTableBytes.megabytes()}")
        appendLine("Индексы котировок · ${storage.pricesIndexBytes.megabytes()}")
        appendLine("Котировок · " + "%,d".format(Locale.ROOT, storage.quoteCount).replace(',', ' '))
        appendLine()
    }
    val queue = report["queue"] as? Map<*, *>
    if (queue != null) {
        appendLine("В очереди: ${queue["pending"]}, из них повторных: ${queue["retrying"]}, отклонено: ${queue["rejected"]}")
    }
    appendLine()
    appendLine("Кэш с момента запуска · попадания / промахи")
    for ((command, value) in report["topCache"] as Map<*, *>) {
        val counters = value as TopCacheStats
        appendLine("$command · ${counters.hits} / ${counters.misses}")
    }
    val stats = report["resources"] as Map<*, *>
    appendLine()
    appendLine("CPU · приложение ${stats["processCpuPercent"].percent()}, окружение ${stats["environmentCpuPercent"].percent()}")
    appendLine("Память процесса · ${stats["processResidentBytes"].memory()}")
    appendLine("Куча JVM · ${memoryShare(stats["heapUsedBytes"], stats["heapMaxBytes"])}")
    appendLine("Свободно памяти в окружении · ${memoryShare(stats["environmentFreeBytes"], stats["environmentMemoryBytes"])}")
    append("Процессоров: ${stats["availableProcessors"]} · потоков JVM: ${stats["threads"]}")
}
