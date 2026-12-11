package tickerping

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.LoggingEvent
import java.io.IOException
import kotlin.test.*

class LoggingTest {
    @Test
    fun onlyWarningsAndErrorsReachTheConsole() {
        assertFalse(log.isDebugEnabled)
        assertFalse(log.isInfoEnabled)
        assertTrue(log.isWarnEnabled && log.isErrorEnabled)
        correlated("poll-42") {
            log.warn("test-warning", ApiFailure(503, null))
        }
        assertContains(recentErrors.report(), "WARN correlationId=poll-42 test-warning")
        assertNotEquals("poll-42", correlationId())
    }

    @Test
    fun stackFramesAreVisibleButSensitiveMessagesAreNot() {
        val error = IOException("secret-url", IllegalArgumentException("secret-body"))
        val event = LoggingEvent("test", log as Logger, Level.ERROR, "quote failure", error, null)
        val text = SafeLogLayout().doLayout(event)
        assertContains(text, "LoggingTest.")
        assertContains(text, "Caused by: java.lang.IllegalArgumentException")
        assertFalse("secret-" in text)
        assertFalse("secret-" in recentErrors.report())
    }

    @Test
    fun recentErrorsAreBoundedAndNewestFirst() {
        val history = RecentErrors()
        assertContains(history.report(), "нет")
        repeat(11) { history.add("item-$it") }
        val text = history.report()
        assertFalse("item-0" in text)
        assertTrue(text.indexOf("item-10") < text.indexOf("item-9"))
        assertTrue(text.endsWith("item-1"))
    }

    @Test
    fun alertsOnlyForLongOutagesAndOnlyOncePerTransition() {
        val pending = MarketOutage(100, false)
        assertNull(pending.notice(Market.MOEX, false, 999))
        assertNull(pending.notice(Market.MOEX, true, 999))
        assertContains(pending.notice(Market.MOEX, false, 1000)!!, "MOEX")
        val announced = pending.copy(notified = true)
        assertNull(announced.notice(Market.MOEX, false, 1300))
        assertContains(announced.notice(Market.MOEX, true, 1300)!!, "20 мин")
    }
}
