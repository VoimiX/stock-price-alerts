package tickerping.notification

import java.io.IOException
import java.sql.Connection
import tickerping.http.ApiFailure
import tickerping.http.json
import tickerping.logging.log
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.telegram.finishAnswer

private data class PendingMessage(val id: Long, val content: OutgoingMessage, val attempts: Int)

private fun Connection.claimMessage(): PendingMessage? {
    // A lease outlasts the 40-second HTTP timeout and expires if the worker stops.
    val message = rows("""select m.id, m.body, coalesce(d.attempts, 0), s.market, s.symbol, s.name, m.chat_id, m.reply_markup, m.photo
        from messages m left join message_delivery d on d.message_id=m.id
        left join stocks s on s.id=m.stock_id
        where (d.message_id is null or d.next_attempt_at <= now())
          and not exists (select 1 from message_delivery
              where last_error='HTTP 429' and next_attempt_at > now())
        order by m.id limit 1 for update of m skip locked""") {
        val content = OutgoingMessage(it.getString(2), it.getString(4), it.getString(5), it.getString(6),
            it.getString(7), it.getString(8)?.let { markup -> json.readTree(markup) }, it.getBytes(9))
        PendingMessage(it.getLong(1), content, it.getInt(3) + 1)
    }.firstOrNull() ?: return null
    change("""insert into message_delivery(message_id, attempts, next_attempt_at)
        values (?, ?, now() + interval '1 minute')
        on conflict(message_id) do update set attempts=excluded.attempts,
            next_attempt_at=excluded.next_attempt_at, last_error=null""", message.id, message.attempts)
    return message
}

private fun Connection.countDelivery(outcome: String) {
    change("""insert into delivery_daily(day, outcome, total)
        values ((now() at time zone 'Europe/Moscow')::date, ?, 1)
        on conflict(day, outcome) do update set total=delivery_daily.total+1""", outcome)
}

internal fun deliverNext(send: (OutgoingMessage) -> Unit) {
    val message = transaction { claimMessage() } ?: return
    try {
        send(message.content)
    } catch (e: IOException) {
        val failure = e as? ApiFailure
        val reason = failure?.let { "HTTP ${it.code}" } ?: e.javaClass.simpleName
        val permanent = failure?.code in listOf(400, 403, 413) && failure?.retryAfter == null
        val delay = failure?.retryAfter ?: minOf(300L, 5L shl (message.attempts - 1).coerceAtMost(6))
        transaction {
            val updated = change("""update message_delivery set last_error=?,
                next_attempt_at=case when ? then null else now() + ? * interval '1 second' end
                where message_id=? and attempts=?""", reason, permanent, delay, message.id, message.attempts)
            if (updated == 1) countDelivery(reason)
            if (permanent) finishAnswer(message.id, delivered = false)
        }
        val detail = "Telegram · сообщение ${message.id} · попытка ${message.attempts} · $reason"
        if (permanent) log.error("$detail · отклонено", e) else log.warn("$detail · повтор через $delay с", e)
        return
    }
    transaction {
        finishAnswer(message.id, delivered = true)
        rows("""delete from messages where id=?
            returning case when stock_id is not null then 'alert' else reply_type end""",
            message.id) { it.getString(1) }.singleOrNull()?.let { countDelivery(it) }
    }
}
