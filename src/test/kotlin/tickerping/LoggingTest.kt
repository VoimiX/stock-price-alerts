package tickerping

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.LoggingEvent
import java.io.IOException
import java.nio.file.Files
import kotlin.test.*
import tickerping.http.ApiFailure
import tickerping.logging.ErrorLog
import tickerping.logging.SafeLogLayout
import tickerping.logging.correlated
import tickerping.logging.correlationId
import tickerping.logging.errorLog
import tickerping.logging.log
import tickerping.market.Market
import tickerping.monitoring.MarketOutage

class LoggingTest {
    @Test
    fun onlyWarningsAndErrorsReachTheConsole() {
        assertFalse(log.isDebugEnabled)
        assertFalse(log.isInfoEnabled)
        assertTrue(log.isWarnEnabled && log.isErrorEnabled)
        correlated("poll-42") {
            log.warn("test-warning", ApiFailure(503, null))
        }
        assertContains(errorLog.report(), "WARN correlationId=poll-42 test-warning")
        assertNotEquals("poll-42", correlationId())
    }

    @Test
    fun thirdPartyLogsStayOutOfApplicationFiles() {
        correlated("external-test") {
            org.slf4j.LoggerFactory.getLogger("external.library").warn("foreign-warning")
        }
        assertFalse("external-test" in errorLog.report())
    }

    @Test
    fun stackFramesAreVisibleButSensitiveMessagesAreNot() {
        val error = IOException("secret-url", IllegalArgumentException("secret-body"))
        val event = LoggingEvent("test", log as Logger, Level.ERROR, "quote failure", error, null)
        val text = SafeLogLayout().doLayout(event)
        assertEquals(text, SafeLogLayout().doLayout(event))
        assertContains(text, "LoggingTest.")
        assertContains(text, "Caused by: java.lang.IllegalArgumentException")
        assertFalse("secret-" in text)
        assertFalse("secret-" in errorLog.report())
    }

    @Test
    fun readsNewestTenAcrossRotatedLogsAfterRestart() {
        val dir = Files.createTempDirectory("tickerping-test")
        try {
            fun entry(n: Int) = "2026-12-11T22:00:00Z WARN correlationId=test-$n Ошибка $n\n    at frame\n"
            assertContains(ErrorLog(dir).report(), "нет")
            Files.writeString(dir.resolve("tickerping.4.log"), (1..9).joinToString("") { entry(it) })
            Files.writeString(dir.resolve("tickerping.2.log"), entry(10))
            Files.writeString(dir.resolve("tickerping.1.log"), entry(11))
            Files.writeString(dir.resolve("tickerping.log"), entry(12).replace("WARN", "ERROR") +
                "2026-12-11T22:01:00Z INFO correlationId=skip ignore\nCaused by: secret\n")
            val text = ErrorLog(dir).report()
            assertEquals((12 downTo 3).toList(), Regex("Ошибка ([0-9]+)").findAll(text).map { it.groupValues[1].toInt() }.toList())
            assertContains(text, "12.12 01:00:00 ERROR")
            assertFalse("frame" in text || "secret" in text || "ignore" in text)
            assertEquals(text, ErrorLog(dir).report())
        } finally {
            dir.toFile().deleteRecursively()
        }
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
