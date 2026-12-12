package tickerping.telegram

import com.fasterxml.jackson.databind.JsonNode
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLTransientException
import tickerping.logging.log
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.scheduler.jobs

private const val MAX_ATTEMPTS = 3

internal fun processUpdate(update: JsonNode, handle: Connection.() -> Unit) {
    val id = update.required("update_id").longValue()
    transaction {
        val cursor = rows("select next_id from bot_cursor where id=1 for update") { it.getLong(1) }.singleOrNull()
        if (cursor != null && id < cursor) return@transaction
        for (attempt in 1..MAX_ATTEMPTS) {
            val point = setSavepoint()
            try {
                handle()
                break
            } catch (e: Exception) {
                if (e is InterruptedException || e is SQLTransientException || jobs.stopping) throw e
                // Connection loss, shutdown, timeouts and transaction conflicts must not consume an update.
                if (e is SQLException && e.sqlState?.take(2) !in setOf("22", "23")) throw e
                rollback(point)
                releaseSavepoint(point)
                if (attempt < MAX_ATTEMPTS) continue
                change("""insert into failed_updates(update_id, payload, attempts, error_type)
                    values (?, ?, ?, ?) on conflict(update_id) do nothing""",
                    id, update.toString(), attempt, e.javaClass.simpleName)
                log.error("Не удалось обработать обновление Telegram $id", e)
            }
        }
        change("insert into bot_cursor values(1,?) on conflict(id) do update set next_id=excluded.next_id", id + 1)
    }
}
