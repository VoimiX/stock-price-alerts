package tickerping

import java.util.concurrent.TimeUnit
import kotlin.test.*
import tickerping.market.Market
import tickerping.market.Quote
import tickerping.market.QuoteCursor
import tickerping.monitoring.finishRecovery
import tickerping.monitoring.prepareRecovery
import tickerping.monitoring.storePrices
import tickerping.persistence.change
import tickerping.persistence.initialize
import tickerping.persistence.rows
import tickerping.persistence.transaction

class AlertTest : PostgresTest() {
    private fun movement(price: String, minutes: Int = 10) {
        watch()
        ingest(quote(0, "100"))
        ingest(quote(minutes, price))
    }

    @Test
    fun threePercentInTenMinutes() {
        movement("103")
        assertEquals("↑ 3,00% за 10 мин\n100 ₽ (13:00) → 103 ₽ (13:10) МСК", messages().single())
    }

    @Test
    fun belowThreshold() {
        movement("101.99")
        assertTrue(messages().isEmpty())
    }

    @Test
    fun exactlyTwoPercentDoesNotExceedThreshold() {
        movement("102")
        watch("MOEX:GAZP")
        ingest(quote(0, "100"), quote(10, "98"), ticker = "MOEX:GAZP")
        assertTrue(messages().isEmpty())
    }

    @Test
    fun fiveMinutesIsTheMinimumInterval() {
        movement("105", 4)
        assertTrue(messages().isEmpty())
        ingest(quote(5, "105"))
        assertContains(messages().single(), "↑ 5,00% за 5 мин")
    }

    @Test
    fun replayDoesNotDuplicatePricesOrAlerts() {
        movement("103")
        ingest(quote(0, "100"), quote(10, "103"))
        assertEquals(1, messages().size)
        assertEquals(2, transaction { rows("select count(*) from prices") { it.getInt(1) }.single() })
    }

    @Test
    fun anotherRiseFromLastAlert() {
        movement("103")
        ingest(quote(15, "105"), quote(20, "105.163"))
        assertEquals(2, messages().size)
        assertContains(messages().last(), "↑ 2,10% за 10 мин")
    }

    @Test
    fun reversalFromLastAlert() {
        movement("103")
        ingest(quote(20, "100.837"))
        assertEquals(2, messages().size)
        assertContains(messages().last(), "↓ 2,10% за 10 мин")
    }

    @Test
    fun loweringThresholdPreservesAnchorAndCursor() {
        movement("103")
        watch(threshold = "1")
        transaction {
            val state = rows("select checked, alert_ts from watches") { it.getLong(1) to it.getLong(2) }.single()
            assertEquals(start + 600 to start + 600, state)
        }
        ingest(quote(10, "103"), quote(20, "103.5"))
        assertEquals(1, messages().size)
        ingest(quote(30, "104.1"))
        assertContains(messages()[1], "↑ 1,07%")
    }

    @Test
    fun freshJvmResumesFromPersistedAlert() {
        movement("103")
        val process = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/java", "-cp", System.getProperty("test.classpath"),
            RestartProbe::class.java.name, start.toString()
        ).inheritIO().start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        assertEquals(2, messages().size)
        assertContains(messages().last(), "↓ 2,10% за 20 мин")
    }

    @Test
    fun outageProducesOneSummaryForTheWholeMarket() {
        val other = "MOEX:GAZP"
        for (ticker in listOf(symbol, other)) {
            watch(ticker)
            ingest(quote(0, "100"), ticker = ticker)
        }
        val resumed = start + 3600
        transaction {
            change("insert into quote_polls(market,finished,total,updated,failed) values ('MOEX',?,2,2,0)", start)
            assertEquals(setOf(symbol, other), prepareRecovery(Market.MOEX, resumed))
        }
        ingest(quote(10, "110"), quote(60, "105"), recovering = true)
        ingest(quote(60, "96"), ticker = other, recovering = true)
        assertTrue(messages().isEmpty())
        repeat(2) { transaction { finishRecovery(Market.MOEX, resumed) } }
        val summary = messages().single()
        assertContains(summary, "Мониторинг MOEX восстановлен")
        assertContains(summary, "Загружено котировок: 3")
        assertContains(summary, "SBER +5,00%")
        assertContains(summary, "GAZP -4,00%")
    }
}

// Exercise startup and price processing with a new pool and no in-memory state.
object RestartProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        check(System.getenv("JDBC_URL") == PostgresTest.TEST_URL)
        initialize()
        val start = args.single().toLong()
        storePrices(QuoteCursor("MOEX:SBER", start + 600), listOf(
            Quote(start + 1200, "103.5".toBigDecimal()),
            Quote(start + 1800, "100.837".toBigDecimal())
        ))
    }
}
