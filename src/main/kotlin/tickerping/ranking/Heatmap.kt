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
internal data class MarketMap(val session: MainSession, val asOf: Long, val tiles: List<MapTile>, val watched: Int) {
    val date: String = session.day.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
    val time: String = Instant.ofEpochSecond(asOf).atZone(ZoneId.of("Europe/Moscow")).toLocalTime().toString()
    val coverage: String? get() = if (tiles.size < watched) "${tiles.size} из $watched акций" else null
    val caption: String get() = buildString {
        if (!session.active) append("⚠️ Показана последняя завершённая сессия.\n")
        append("Мосбиржа · $date · котировки до $time МСК\n")
        coverage?.let { append("На карте $it. ") }
        append("Площадь — оборот в ₽, цвет — изменение цены с открытия.")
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

internal data class MapSnapshot(val data: MarketMap, val png: ByteArray?)
@Volatile private var currentMap: MapSnapshot? = null

internal fun startHeatmap() {
    if (Market.MOEX !in Market.enabled) return
    loop("heatmap", 120000, timeoutSeconds = 300, retryDelay = 30000) {
        val data = transaction {
            createStatement().use { it.execute("set local statement_timeout = '10s'") }
            readMarketMap(Instant.now())
        }
        if (currentMap?.data != data) {
            val png = if (data.tiles.isEmpty()) null else renderMap(data)
            currentMap = MapSnapshot(data, png)
        }
    }
}

internal fun Connection.enqueueMap(chat: Long, now: Instant = Instant.now(), snapshot: MapSnapshot? = currentMap): String? {
    if (Market.MOEX !in Market.enabled) return "Мониторинг Мосбиржи отключён."
    val session = mainSession(now)
    val warning = if (session.active) "" else "⚠️ Основная сессия завершена. "
    if (snapshot == null || snapshot.data.session != session || snapshot.png == null)
        return warning + "Для карты пока нет данных. Повторите /map через пару минут."
    change("insert into messages(body, chat_id, photo) values (?,?,?)", snapshot.data.caption, chat, snapshot.png)
    return null
}
