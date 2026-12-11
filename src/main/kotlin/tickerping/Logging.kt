package tickerping

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.LayoutBase
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal val log = LoggerFactory.getLogger("tickerping")
internal fun correlationId() = MDC.get("correlationId") ?: UUID.randomUUID().toString().take(12)

internal inline fun <T> correlated(id: String = correlationId(), action: () -> T): T {
    val previous = MDC.get("correlationId")
    MDC.put("correlationId", id)
    return try {
        action()
    } finally {
        if (previous == null) MDC.remove("correlationId") else MDC.put("correlationId", previous)
    }
}

internal class RecentErrors {
    private val entries = ArrayDeque<String>()

    @Synchronized
    fun add(entry: String) {
        if (entries.size == 10) entries.removeFirst()
        entries.addLast(entry.take(320))
    }

    @Synchronized
    fun report(): String = if (entries.isEmpty()) "С момента запуска предупреждений и ошибок нет."
        else entries.reversed().joinToString("\n\n", prefix = "WARN и ERROR · МСК · с момента запуска\n\n")
}

internal val recentErrors = RecentErrors()

// Only the application logger supplies controlled descriptions. Third-party messages
// and exception messages can contain credentials, request URLs, SQL or chat text.
class SafeLogLayout : LayoutBase<ILoggingEvent>() {
    private val time = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.of("Europe/Moscow"))

    override fun doLayout(event: ILoggingEvent): String = buildString {
        val at = Instant.ofEpochMilli(event.timeStamp)
        val id = event.mdcPropertyMap["correlationId"] ?: correlationId()
        val detail = if (event.loggerName == "tickerping") event.formattedMessage else event.loggerName
        val error = event.throwableProxy
        val summary = "${event.level} correlationId=$id $detail" +
            (error?.let { " · ${it.className.substringAfterLast('.')}" } ?: "")
        recentErrors.add("${time.format(at)} $summary")
        appendLine("$at $summary")
        var cause = error
        while (cause != null) {
            if (cause !== error) appendLine("Caused by: ${cause.className}")
            for (frame in cause.stackTraceElementProxyArray.orEmpty()) {
                appendLine("    at ${frame.stackTraceElement}")
            }
            cause = cause.cause
        }
    }
}
