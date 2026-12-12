package tickerping

import org.junit.Assume.assumeTrue
import kotlin.test.BeforeTest
import kotlin.test.assertTrue
import java.time.Instant

abstract class PostgresTest {
    protected val symbol = "MOEX:SBER"
    protected val start = Instant.parse("2026-12-11T10:00:00Z").epochSecond

    @BeforeTest
    fun resetTestDatabase() {
        assumeTrue("Run with compose.test.yaml", System.getenv("JDBC_URL") == TEST_URL)
        initialize()
        transaction {
            change("truncate bot_users, feedback, feedback_drafts, messages, message_delivery, prices, stocks, watches, muted, quote_polls, recovery")
        }
    }

    protected fun watch(ticker: String = symbol, threshold: String = "2") = transaction {
        assertTrue(command("/watch $ticker 24h $threshold", isAdmin = true).startsWith("Правило сохранено"))
    }

    protected fun quote(minutes: Int, price: String) = Quote(start + minutes * 60L, price.toBigDecimal())

    protected fun ingest(vararg quotes: Quote, ticker: String = symbol, recovering: Boolean = false) {
        storePrices(QuoteCursor(ticker, start, recovering), quotes.toList())
    }

    protected fun messages() = transaction {
        rows("select body from messages order by id") { it.getString(1) }
    }

    companion object {
        const val TEST_URL = "jdbc:postgresql://test-db:5432/tickerping_test"
    }
}
