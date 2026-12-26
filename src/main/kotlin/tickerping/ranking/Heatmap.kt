package tickerping.ranking

import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tickerping.logging.log
import tickerping.market.Market
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction
import tickerping.scheduler.loop

internal const val ROLLING_MAP_MINUTES = 15L

internal data class MapTile(val ticker: String, val turnover: Double, val percent: Double)
internal data class MarketMap(val session: MainSession?, val asOf: Long, val tiles: List<MapTile>, val watched: Int,
    val period: TopPeriod = TopPeriod.SESSION) {
    val date: String = Instant.ofEpochSecond(asOf).atZone(ZoneId.of("Europe/Moscow")).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
    val time: String = Instant.ofEpochSecond(asOf).atZone(ZoneId.of("Europe/Moscow")).toLocalTime().toString()
    val coverage: String? get() = if (tiles.size < watched) "${tiles.size} из $watched акций" else null
    val caption: String get() = buildString {
        if (session?.active == false) append("⚠️ Показана последняя завершённая сессия.\n")
        if (session == null) append("За последние ${period.label} · ")
        append("Мосбиржа · $date · котировки до $time МСК\n")
        coverage?.let { append("На карте $it. ") }
        append(if (session == null) "Площадь — оборот в ₽ за ${period.label}, цвет — изменение цены за этот период."
            else "Площадь — оборот в ₽ за показанную сессию, цвет — изменение цены с закрытия предыдущей основной сессии.")
        if (tiles.size < watched) append("\nБумаги без оборота или полных данных пропущены.")
    }
}

internal fun Connection.readMarketMap(now: Instant): MarketMap {
    val session = mainSession(now)
    val previous = mainSession(Instant.ofEpochSecond(session.start - 1))
    val end = minOf(session.end, now.epochSecond)
    val data = rows("""select s.symbol, last_quote.ts, x.amount, prev.price, last_quote.price
        from (select distinct symbol from watches where symbol like 'MOEX:%') w
        left join stocks s on s.market='MOEX' and w.symbol='MOEX:' || s.symbol
        left join lateral (
            select price from prices where stock_id=s.id and ts>? and ts<=?
            order by ts desc limit 1
        ) prev on true
        left join lateral (
            select ts, price from prices where stock_id=s.id and ts>? and ts<=?
            order by ts desc limit 1
        ) last_quote on true
        left join lateral map_turnover(s.id, ?, ?) x on not x.incomplete
        order by x.amount desc nulls last, s.symbol""",
        previous.start, previous.end, session.start, end, session.start, end) {
        val base = it.getDouble(4)
        val amount = it.getDouble(3)
        if (base <= 0 || amount <= 0) null else it.getLong(2) to MapTile(it.getString(1), amount,
            (it.getDouble(5) - base) * 100 / base)
    }
    val complete = data.filterNotNull()
    return MarketMap(session, complete.maxOfOrNull { it.first } ?: session.start, complete.map { it.second }, data.size)
}

internal fun Connection.readRollingMap(period: TopPeriod, now: Instant, missing: MutableList<String> = mutableListOf()): MarketMap {
    require(period == TopPeriod.WEEK || period == TopPeriod.MONTH)
    val start = now.epochSecond - period.days * 86400
    val data = rows("""select w.symbol, a.price, last_quote.price, x.amount, last_quote.ts, x.incomplete
        from (select distinct symbol from watches where symbol like 'MOEX:%') w
        left join stocks s on s.market='MOEX' and w.symbol='MOEX:' || s.symbol
        left join lateral (select price from prices where stock_id=s.id and ts<=?
            order by ts desc limit 1) a on true
        left join lateral (
            select price, ts from prices where stock_id=s.id and ts<=? order by ts desc limit 1
        ) last_quote on true
        left join lateral map_turnover(s.id, ?, ?) x on true
        order by x.amount desc nulls last, w.symbol""", start, now.epochSecond, start, now.epochSecond) {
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
    return MarketMap(null, complete.maxOfOrNull { it.first } ?: start, complete.map { it.second }, data.size, period)
}

internal data class MapSnapshot(val data: MarketMap, val png: ByteArray?)
@Volatile private var currentMap: MapSnapshot? = null
private val rollingMaps = java.util.concurrent.ConcurrentHashMap<TopPeriod, MapSnapshot>()
private val replay = linkedMapOf<String, Long>()

internal fun nextTurnoverBatch() = synchronized(replay) {
    replay.keys.take(2).associateWith { replay.remove(it)!! }
}

private fun snapshot(data: MarketMap, previous: MapSnapshot?): MapSnapshot =
    if (previous?.data == data) previous else MapSnapshot(data, data.takeIf { it.tiles.isNotEmpty() }?.let(::renderMap))

private fun loadMap(period: TopPeriod, action: Connection.() -> MarketMap): MarketMap {
    val started = System.nanoTime()
    var acquired: Long? = null
    try {
        return transaction {
            acquired = System.nanoTime()
            action()
        }
    } finally {
        val elapsed = (System.nanoTime() - started) / 1_000_000
        if (elapsed >= 1000) {
            val wait = acquired?.let { ((it - started) / 1_000_000).toString() } ?: "нет соединения"
            log.warn("Карта $period · БД $elapsed мс · ожидание соединения (мс) $wait")
        }
    }
}

internal fun startHeatmap() {
    if (Market.MOEX !in Market.enabled) return
    loop("heatmap", 120000, timeoutSeconds = 300, retryDelay = 30000) {
        val data = loadMap(TopPeriod.SESSION) {
            createStatement().use { it.execute("set local statement_timeout = '10s'") }
            readMarketMap(Instant.now())
        }
        currentMap = snapshot(data, currentMap)
    }
    val rollingQueryLock = Any()
    for (period in listOf(TopPeriod.WEEK, TopPeriod.MONTH)) {
        loop("heatmap-${period.name.lowercase()}", ROLLING_MAP_MINUTES * 60_000,
            timeoutSeconds = ROLLING_MAP_MINUTES * 60 + 360, retryDelay = 60000) {
            val missing = mutableListOf<String>()
            // Serialize rolling refreshes before borrowing a connection. PostgreSQL must time out before JDBC.
            val data = synchronized(rollingQueryLock) {
                loadMap(period) {
                    val previousTimeout = networkTimeout
                    val direct = java.util.concurrent.Executor { it.run() }
                    setNetworkTimeout(direct, 55000)
                    try {
                        createStatement().use { it.execute("set local statement_timeout = '45s'") }
                        readRollingMap(period, Instant.now(), missing)
                    } finally {
                        setNetworkTimeout(direct, previousTimeout)
                    }
                }
            }
            synchronized(replay) {
                for (symbol in missing) replay.merge(symbol, period.days * 86400, ::maxOf)
            }
            rollingMaps[period] = snapshot(data, rollingMaps[period])
        }
    }
}

internal fun Connection.enqueueMap(chat: Long, now: Instant = Instant.now(), snapshot: MapSnapshot? = currentMap): String? {
    val session = mainSession(now)
    val warning = if (session.active) "" else "⚠️ Основная сессия завершена. "
    return enqueuePhoto(chat, snapshot?.takeIf { it.data.session == session },
        warning + "Для карты пока нет данных. Повторите /map через пару минут.")
}

internal fun Connection.enqueueRollingMap(chat: Long, period: TopPeriod, snapshot: MapSnapshot? = rollingMaps[period]): String? =
    enqueuePhoto(chat, snapshot?.takeIf { it.data.period == period && it.data.session == null },
        "Для карты за ${period.label} пока нет данных. Повторите /map_${period.name.lowercase()} через $ROLLING_MAP_MINUTES минут.")

private fun Connection.enqueuePhoto(chat: Long, snapshot: MapSnapshot?, unavailable: String): String? {
    if (Market.MOEX !in Market.enabled) return "Мониторинг Мосбиржи отключён."
    if (snapshot?.png == null) return unavailable
    change("insert into messages(body, chat_id, photo) values (?,?,?)", snapshot.data.caption, chat, snapshot.png)
    return null
}
