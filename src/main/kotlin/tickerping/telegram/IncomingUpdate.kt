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

internal fun processUpdate(
    update: JsonNode,
    deadlineMs: Long? = null,
    handle: Connection.() -> Unit
): Boolean {
    fun checkDeadline() {
        if (deadlineMs != null && System.currentTimeMillis() >= deadlineMs) throw java.sql.SQLTimeoutException()
    }
    val id = update.required("update_id").longValue()
    return transaction {
        checkDeadline()
        if (deadlineMs != null) createStatement().use { it.execute("set local statement_timeout = '3s'") }
        var accepted = true
        // Gateway requests can commit out of update_id order. Claim each ID in the
        // same transaction as the reply. A rollback releases the claim for retry.
        if (deadlineMs != null) {
            val claimed = change("insert into gateway_receipts(update_id) values (?) on conflict do nothing", id)
            if (claimed == 0) return@transaction true
        } else {
            val cursor = rows("select next_id from bot_cursor where id=1 for update") { it.getLong(1) }.singleOrNull()
            if (cursor != null && id < cursor) return@transaction true
        }
        for (attempt in 1..MAX_ATTEMPTS) {
            checkDeadline()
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
                accepted = false
                log.error("Не удалось обработать обновление Telegram $id", e)
            }
        }
        if (deadlineMs == null) change("insert into bot_cursor values(1,?) on conflict(id) do update set next_id=excluded.next_id", id + 1)
        checkDeadline()
        accepted
    }
}
