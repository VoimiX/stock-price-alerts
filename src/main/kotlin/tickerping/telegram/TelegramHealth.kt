package tickerping.telegram

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import tickerping.health.DatabaseStorage
import tickerping.health.HealthState
import tickerping.health.ResourceAverage
import tickerping.health.ResourceAverages
import tickerping.ranking.TopCacheStats

private val storageTime = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Moscow"))
private fun Long.megabytes() = "%.2f МБ".format(Locale.ROOT, this / 1_000_000.0).replace('.', ',')

private fun Any?.percent(): String =
    if (this is Number) "%.1f%%".format(Locale.ROOT, toDouble()).replace('.', ',') else "нет данных"

private fun Any?.memory(): String =
    if (this is Number) "${toLong() / 1_000_000} МБ" else "нет данных"

private fun memoryShare(part: Any?, total: Any?): String {
    val amounts = "${part.memory()} из ${total.memory()}"
    if (part !is Number || total !is Number || total.toLong() <= 0) return amounts
    val percentage = 100.0 * part.toDouble() / total.toDouble()
    return "$amounts (${percentage.percent()})"
}

private fun Any?.rate(): String = when {
    this !is Number -> "нет данных"
    toLong() == 0L -> "0 КБ/с"
    toLong() < 1000 -> "$this Б/с"
    else -> "%.1f КБ/с".format(Locale.ROOT, toDouble() / 1000).replace('.', ',')
}

private fun ResourceAverage.display(format: (Double) -> String): String {
    val result = value?.let(format) ?: return "нет данных"
    return if (samples < 120) "$result ($samples зам.)" else result
}

internal fun formatLinuxMetrics(stats: Map<*, *>, averages: ResourceAverages? = null): String = buildString {
    fun usage(name: String): String {
        val total = stats["${name}TotalBytes"] as? Number ?: return "нет данных"
        if (total.toLong() == 0L) return "отключён"
        return memoryShare(stats["${name}UsedBytes"] as? Number ?: return "нет данных", total)
    }
    appendLine("RAM · ${usage("ram")}")
    if (averages != null) {
        appendLine()
        appendLine("Среднее за последние 2 ч")
        val app = averages.processCpu.display { it.percent() }
        val host = averages.environmentCpu.display { it.percent() }
        appendLine("CPU · приложение $app, окружение $host")
        val ram = averages.ram.display { bytes ->
            val total = (stats["ramTotalBytes"] as? Number)?.toLong()
            if (total == null || total <= 0) bytes.memory()
            else "${bytes.memory()} (${(100 * bytes / total).percent()})"
        }
        appendLine("RAM · $ram")
        appendLine()
    }
    appendLine("SWAP · ${usage("swap")}")
    appendLine("Swap In · ${stats["swapInBytesPerSecond"].rate()} · Swap Out · ${stats["swapOutBytesPerSecond"].rate()}")
    append("I/O Wait · ${stats["ioWaitPercent"].percent()}")
}

private fun statusIcon(status: Any?): String = when (status as HealthState) {
    HealthState.UP -> "✅"
    HealthState.STARTING -> "⏳"
    HealthState.DEGRADED -> "⚠️"
    HealthState.DOWN -> "❌"
}

internal fun formatHealth(report: Map<String, Any?>): String = buildString {
    val uptime = Duration.ofSeconds(report["uptimeSeconds"] as Long)
    appendLine("TickerPing · ${statusIcon(report["status"])}")
    appendLine("В работе ${uptime.toDays()} д ${uptime.toHoursPart()} ч ${uptime.toMinutesPart()} мин ${uptime.toSecondsPart()} с")
    appendLine()
    val db = report["database"] as Map<*, *>
    val latency = db["checkMs"]?.let { " · $it мс" }.orEmpty()
    appendLine("PostgreSQL · ${statusIcon(db["status"])}$latency")
    val markets = report["markets"] as? Map<*, *>
    val tasks = report["workers"] as Map<*, *>
    for ((key, value) in tasks) {
        val name = key.toString()
        val task = value as Map<*, *>
        val label = when (name) {
            "telegram" -> "Telegram"
            "database-metrics" -> "Статистика БД"
            "delivery" -> "Dispatcher"
            "rsi" -> "Расчёт RSI"
            "rankings" -> "Обновление рейтингов"
            "price-cleanup" -> "Очистка котировок"
            else -> name.removePrefix("prices-")
        }
        val market = markets?.get(label) as? Map<*, *>
        appendLine("$label · ${statusIcon(market?.get("status") ?: task["status"])}")
    }
    appendLine()
    val storage = db["storage"] as? DatabaseStorage
    if (storage != null) {
        appendLine("База данных на ${storageTime.format(Instant.parse(storage.measuredAt))} МСК")
        appendLine("Размер БД · ${storage.sizeBytes.megabytes()}")
        appendLine("Данные котировок · ${storage.pricesTableBytes.megabytes()}")
        appendLine("Индексы котировок · ${storage.pricesIndexBytes.megabytes()}")
        val estimate = storage.quoteCount?.let { "≈ " + "%,d".format(Locale.ROOT, it).replace(',', ' ') }
        appendLine("Котировок · ${estimate ?: "нет данных"}")
        appendLine()
    }
    report["failedUpdates"]?.let { appendLine("Пропущено входящих обновлений: $it") }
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
    appendLine(formatLinuxMetrics(stats, report["resourceAverages2h"] as? ResourceAverages))
    appendLine("Память процесса · ${stats["processResidentBytes"].memory()}")
    appendLine("Куча JVM · ${memoryShare(stats["heapUsedBytes"], stats["heapMaxBytes"])}")
    appendLine("Свободно памяти в окружении · ${memoryShare(stats["environmentFreeBytes"], stats["environmentMemoryBytes"])}")
    append("Процессоров: ${stats["availableProcessors"]} · потоков JVM: ${stats["threads"]}")
}
