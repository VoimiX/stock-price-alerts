package tickerping

import java.sql.SQLException
import kotlin.test.*
import tickerping.health.healthReport
import tickerping.http.json
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.telegram.processUpdate

class IncomingUpdateTest : PostgresTest() {
    private fun update(id: Int) = json.readTree("""{"update_id":$id,"message":{"text":"test"}}""")

    @Test
    fun quarantineRollsBackPartialWritesAndAllowsNextUpdate() {
        var attempts = 0
        processUpdate(update(10)) {
            attempts++
            change("insert into messages(body) values ('partial')")
            error("bad update")
        }
        assertEquals(3, attempts)
        processUpdate(update(10)) { fail("Already processed") }
        processUpdate(update(11)) { change("insert into messages(body) values ('next')") }
        assertEquals(listOf("next"), messages())
        transaction {
            assertEquals(12L, rows("select next_id from bot_cursor") { it.getLong(1) }.single())
            assertEquals(update(10), rows("select payload from failed_updates where attempts=3") {
                json.readTree(it.getString(1))
            }.single())
        }
        assertEquals(1L, healthReport()["failedUpdates"])
    }

    @Test
    fun temporaryDatabaseFailureDoesNotAdvanceCursor() {
        assertFailsWith<SQLException> { processUpdate(update(5)) { throw SQLException("lost", "08006") } }
        transaction {
            assertTrue(rows("select 1 from bot_cursor") { true }.isEmpty())
            assertTrue(rows("select 1 from failed_updates") { true }.isEmpty())
        }
    }

    @Test
    fun retryAfterSqlErrorCommitsOnlyOnce() {
        var calls = 0
        processUpdate(update(7)) {
            change("insert into messages(body) values ('once')")
            if (++calls == 1) rows("select 1/0") { it.getInt(1) }
        }
        assertEquals(2, calls)
        assertEquals(listOf("once"), messages())
    }
}
