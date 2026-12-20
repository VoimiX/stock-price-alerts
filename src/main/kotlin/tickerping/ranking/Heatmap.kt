package tickerping.ranking

import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tickerping.market.Market
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.scheduler.loop

internal data class MapTile(val ticker: String, val turnover: Double, val percent: Double)
internal data class MarketMap(val session: MainSession?, val asOf: Long, val tiles: List<MapTile>, val watched: Int) {
    val date: String = Instant.ofEpochSecond(asOf).atZone(ZoneId.of("Europe/Moscow")).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
    val time: String = Instant.ofEpochSecond(asOf).atZone(ZoneId.of("Europe/Moscow")).toLocalTime().toString()
    val coverage: String? get() = if (tiles.size < watched) "${tiles.size} из $watched акций" else null
    val caption: String get() = buildString {
        if (session?.active == false) append("⚠️ Показана последняя завершённая сессия.\n")
        if (session == null) append("За последние 7 дней · ")
        append("Мосбиржа · $date · котировки до $time МСК\n")
        coverage?.let { append("На карте $it. ") }
        append(if (session == null) "Площадь — оборот в ₽ за 7 дней, цвет — изменение цены за этот период."
            else "Площадь — оборот в ₽, цвет — изменение цены с открытия.")
        if (tiles.size < watched) append("\nБумаги без оборота или полных данных пропущены.")
    }
}

internal fun Connection.readMarketMap(now: Instant): MarketMap {
    val session = mainSession(now)
    val data = rows("""select s.symbol, x.ts, x.amount, x.first_open, x.last_close
        from (select distinct symbol from watches where symbol like 'MOEX:%') w
        left join stocks s on w.symbol='MOEX:' || s.symbol
        left join lateral (
            select max(ts) ts, sum(turnover) amount,
                (array_agg(open_price order by ts))[1] first_open,
                (array_agg(price order by ts desc))[1] last_close
            from prices where stock_id=s.id and ts>? and ts<=?
            having count(turnover)=count(*) and sum(turnover)>0
        ) x on true order by x.amount desc nulls last, s.symbol""",
        session.start, minOf(session.end, now.epochSecond)) {
        val open = it.getDouble(4)
        if (open <= 0) null else it.getLong(2) to MapTile(it.getString(1), it.getDouble(3),
            (it.getDouble(5) - open) * 100 / open)
    }
    val complete = data.filterNotNull()
    return MarketMap(session, complete.maxOfOrNull { it.first } ?: session.start, complete.map { it.second }, data.size)
}

internal val weekSeconds = TopPeriod.WEEK.days * 86400

internal fun Connection.readWeekMap(now: Instant, missing: MutableList<String> = mutableListOf()): MarketMap {
    val start = now.epochSecond - weekSeconds
    val data = rows("""select w.symbol, a.price, x.last_close, x.amount, x.ts, x.incomplete
        from (select distinct symbol from watches where symbol like 'MOEX:%') w
        left join stocks s on s.market='MOEX' and w.symbol='MOEX:' || s.symbol
        left join lateral (select price from prices where stock_id=s.id and ts<=?
            order by ts desc limit 1) a on true
        left join lateral (
            select sum(turnover) amount, max(ts) ts, bool_or(turnover is null) incomplete,
                (array_agg(price order by ts desc))[1] last_close
            from prices where stock_id=s.id and ts>? and ts<=?
        ) x on true order by x.amount desc nulls last, w.symbol""", start, start, now.epochSecond) {
        val symbol = it.getString(1)
        val base = it.getDouble(2)
        val amount = it.getDouble(4)
        if (it.getBoolean(6)) {
            missing.add(symbol)
            null
        } else if (base <= 0 || amount <= 0) null
        else it.getLong(5) to MapTile(symbol.substringAfter(':'), amount, (it.getDouble(3) - base) * 100 / base)
    }
    val complete = data.filterNotNull()
    return MarketMap(null, complete.maxOfOrNull { it.first } ?: start, complete.map { it.second }, data.size)
}

internal data class MapSnapshot(val data: MarketMap, val png: ByteArray?)
@Volatile private var currentMap: MapSnapshot? = null
@Volatile private var weekMap: MapSnapshot? = null
private val replay = java.util.concurrent.ConcurrentLinkedQueue<String>()

internal fun nextTurnoverBatch() = List(2) { replay.poll() }.filterNotNull().toSet()

private fun snapshot(data: MarketMap, previous: MapSnapshot?): MapSnapshot =
    if (previous?.data == data) previous else MapSnapshot(data, data.takeIf { it.tiles.isNotEmpty() }?.let(::renderMap))

internal fun startHeatmap() {
    if (Market.MOEX !in Market.enabled) return
    loop("heatmap", 120000, timeoutSeconds = 300, retryDelay = 30000) {
        val data = transaction {
            createStatement().use { it.execute("set local statement_timeout = '10s'") }
            readMarketMap(Instant.now())
        }
        currentMap = snapshot(data, currentMap)
    }
    loop("heatmap-week", 300000, timeoutSeconds = 660, retryDelay = 60000) {
        val missing = mutableListOf<String>()
        val data = transaction {
            createStatement().use { it.execute("set local statement_timeout = '30s'") }
            readWeekMap(Instant.now(), missing)
        }
        if (replay.isEmpty()) replay.addAll(missing)
        weekMap = snapshot(data, weekMap)
    }
}

internal fun Connection.enqueueMap(chat: Long, now: Instant = Instant.now(), snapshot: MapSnapshot? = currentMap): String? {
    val session = mainSession(now)
    val warning = if (session.active) "" else "⚠️ Основная сессия завершена. "
    return enqueuePhoto(chat, snapshot?.takeIf { it.data.session == session },
        warning + "Для карты пока нет данных. Повторите /map через пару минут.")
}

internal fun Connection.enqueueWeekMap(chat: Long, snapshot: MapSnapshot? = weekMap): String? =
    enqueuePhoto(chat, snapshot?.takeIf { it.data.session == null },
        "Для карты за 7 дней пока нет данных. Повторите /map_week через 5 минут.")

private fun Connection.enqueuePhoto(chat: Long, snapshot: MapSnapshot?, unavailable: String): String? {
    if (Market.MOEX !in Market.enabled) return "Мониторинг Мосбиржи отключён."
    if (snapshot?.png == null) return unavailable
    change("insert into messages(body, chat_id, photo) values (?,?,?)", snapshot.data.caption, chat, snapshot.png)
    return null
}
