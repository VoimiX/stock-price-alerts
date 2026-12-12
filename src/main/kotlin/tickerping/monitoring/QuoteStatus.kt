package tickerping.monitoring

import java.lang.management.ManagementFactory
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tickerping.market.Market
import tickerping.market.moex.MoexQuoteLoader
import tickerping.persistence.change
import tickerping.persistence.latestPrices
import tickerping.persistence.rows

internal data class LoadResult(val updated: Int, val failed: Int, val sourceAvailable: Boolean? = null)

internal fun Connection.recordPoll(market: Market, total: Int, result: LoadResult, time: Long) {
    change("""insert into quote_polls(market,finished,total,updated,failed,last_data)
        values(?,?,?,?,?,case when ? > 0 then ?::bigint end)
        on conflict(market) do update set finished=excluded.finished,total=excluded.total,
        updated=excluded.updated,failed=excluded.failed,last_data=coalesce(excluded.last_data,quote_polls.last_data)""",
        market.name,time,total,result.updated,result.failed,result.updated,time)
}

private val statusTime = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Moscow"))
private fun stamp(epoch: Long?) = epoch?.let { statusTime.format(Instant.ofEpochSecond(it)) } ?: "нет данных"

internal fun Connection.quoteStatus(now: Instant = Instant.now()): String = buildString {
    appendLine("Котировки на ${stamp(now.epochSecond)} МСК")
    val uptime = Duration.ofMillis(ManagementFactory.getRuntimeMXBean().uptime)
    appendLine("Время работы сервиса: ${uptime.toDays()} д ${uptime.toHoursPart()} ч ${uptime.toMinutesPart()} мин ${uptime.toSecondsPart()} с")
    for (market in Market.enabled) {
        val latest = latestPrices(market).map { (symbol, time) -> symbol.substringAfter(':') to time }
        appendLine()
        val count = latest.size
        val unit = when {
            count % 100 in 11..14 -> "тикеров"
            count % 10 == 1 -> "тикер"
            count % 10 in 2..4 -> "тикера"
            else -> "тикеров"
        }
        appendLine("$market · отслеживается $count $unit")
        if (market == Market.MOEX) {
            MoexQuoteLoader.circuit.nextProbe?.let {
                appendLine("Опрос приостановлен. Следующая проверка: ${stamp(it.epochSecond)} МСК.")
            }
        }
        val poll = rows("select finished,total,updated,failed,last_data from quote_polls where market=?",market.name) {
            "Последний завершённый опрос: ${stamp(it.getLong(1))} МСК.\n" +
                "Проверено тикеров: ${it.getInt(2)}. С новыми котировками: ${it.getInt(3)}. Ошибок: ${it.getInt(4)}.\n" +
                "Последний опрос с новыми котировками: ${stamp(it.getObject(5, java.lang.Long::class.java)?.toLong())}."
        }.firstOrNull()
        appendLine(poll ?: "Завершённых опросов ещё нет.")
        appendLine("Последняя котировка: ${stamp(latest.mapNotNull { it.second }.maxOrNull())}.")
        val missing = latest.filter { it.second == null }.map { it.first }
        val stale = latest.filter { (_, ts) -> ts != null && ts < now.epochSecond - 1800 }.map { it.first }
        if (missing.isNotEmpty()) appendLine("Без истории: ${missing.joinToString()}.")
        if (stale.isNotEmpty()) appendLine("Котировка старше 30 мин: ${stale.joinToString()}.")
    }
}.trimEnd()
