package tickerping.logging

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.LayoutBase
import java.time.Instant
import java.util.UUID
import org.slf4j.LoggerFactory
import org.slf4j.MDC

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

// Only the application logger supplies controlled descriptions. Third-party messages
// and exception messages can contain credentials, request URLs, SQL or chat text.
class SafeLogLayout : LayoutBase<ILoggingEvent>() {

    override fun doLayout(event: ILoggingEvent): String = buildString {
        val at = Instant.ofEpochMilli(event.timeStamp)
        // Both appenders format the same event, even outside a worker's MDC scope.
        val id = event.mdcPropertyMap["correlationId"]
            ?: "${event.timeStamp.toString(16)}-${System.identityHashCode(event).toUInt().toString(16)}"
        val detail = if (event.loggerName == "tickerping") event.formattedMessage else event.loggerName
        val error = event.throwableProxy
        val summary = "${event.level} correlationId=$id $detail" +
            (error?.let { " · ${it.className.substringAfterLast('.')}" } ?: "")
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
