package tickerping

import java.time.Instant
import kotlin.test.*
import tickerping.persistence.transaction
import tickerping.ranking.TopPeriod
import tickerping.ranking.topMovers

class RankingTest : PostgresTest() {
    @Test
    fun sundayBoundaryUsesFridaysLastClose() {
        watch()
        ingest(quote(0, "90"), quote(300, "100"))
        val monday = Instant.ofEpochSecond(start + 3 * 86400)
        assertEquals(emptyList(), transaction { topMovers(TopPeriod.DAY, monday) })
        ingest(quote(3 * 1440, "104"))
        assertEquals(listOf("🟩 Топ-5 по росту за 24 часа:\nSBER  +4,00%"),
            transaction { topMovers(TopPeriod.DAY, monday) })
    }

    @Test
    fun rankingsIncludeGapsAndLimitEachDirectionToFive() {
        for (i in 1..6) {
            for ((ticker, direction) in listOf("MOEX:UP$i" to 1, "MOEX:DOWN$i" to -1)) {
                watch(ticker)
                // The first trade inside the period would reverse the sign of the move.
                ingest(quote(-1, "100"), quote(1, (100 + 10 * direction).toString()),
                    quote(10, (100 + i * direction).toString()), ticker = ticker)
            }
        }
        val expected = listOf(
            "🟩 Топ-5 по росту за 24 часа:\n" + (6 downTo 2).joinToString("\n\n") { "UP$it  +$it,00%" },
            "🟥 Топ-5 по падению за 24 часа:\n" + (6 downTo 2).joinToString("\n\n") { "DOWN$it  -$it,00%" }
        )
        assertEquals(expected, transaction { topMovers(TopPeriod.DAY, Instant.ofEpochSecond(start + 86400)) })
    }

    @Test
    fun allPeriodsRequireHistoryAndAtLeastOnePercent() {
        for (ticker in listOf(symbol, "MOEX:PHOR", "MOEX:GAZP")) watch(ticker)
        val now = Instant.ofEpochSecond(start + 30 * 86400)
        ingest(quote(0, "100"), quote(23 * 1440, "100"), quote(29 * 1440, "100"), quote(30 * 1440, "101"))
        ingest(quote(0, "100"), quote(30 * 1440, "99.01"), ticker = "MOEX:PHOR")
        ingest(quote(30 * 1440 - 5, "100"), quote(30 * 1440, "120"), ticker = "MOEX:GAZP")
        for (period in TopPeriod.entries - TopPeriod.SESSION) {
            assertEquals("🟩 Топ-5 по росту за ${period.label}:\nSBER  +1,00%",
                transaction { topMovers(period, now) }.single())
        }
    }
}
