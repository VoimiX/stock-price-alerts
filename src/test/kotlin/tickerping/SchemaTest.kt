package tickerping

import kotlin.test.*
import tickerping.persistence.change
import tickerping.persistence.connection
import tickerping.persistence.initializeSchema
import tickerping.persistence.rows
import tickerping.persistence.save
import tickerping.persistence.stockId

class SchemaTest : PostgresTest() {
    @Test
    fun upgradePreservesRowsIndexesAndSequences() {
        connection().use { db ->
            db.autoCommit = false
            try {
                with(db) {
                    assertEquals("tp", rows("select current_schema()") { it.getString(1) }.single())
                    val id = stockId(symbol)
                    save(id, listOf(quote(0, "100")))
                    change("insert into bot_cursor values (1, 123)")
                    change("insert into watches(symbol, days, threshold) values (?, 1, 2)", symbol)
                    for (table in listOf("stocks", "prices", "bot_cursor", "watches", "messages")) {
                        change("alter table tp.$table set schema public")
                    }
                    initializeSchema()
                    initializeSchema()
                    assertEquals(123, rows("select next_id from tp.bot_cursor") { it.getInt(1) }.single())
                    assertEquals(id, stockId(symbol))
                    assertTrue(stockId("MOEX:GAZP") > id)
                    assertEquals(100, rows("select price from prices") { it.getInt(1) }.single())
                    assertTrue(rows("""select to_regclass('public.prices') is null
                        and to_regclass('tp.prices_pkey') is not null
                        and pg_get_serial_sequence('tp.messages','id') like 'tp.%'""") { it.getBoolean(1) }.single())
                }
            } finally {
                db.rollback()
            }
        }
    }
}
