package tickerping

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val pool by lazy {
    val config = HikariConfig().apply {
        poolName = "TickerPing"
        jdbcUrl = System.getenv("JDBC_URL") ?: "jdbc:postgresql://db:5432/tickerping?connectTimeout=3&socketTimeout=15"
        username = "tickerping"
        password = System.getenv("POSTGRES_PASSWORD")
        addDataSourceProperty("ApplicationName", poolName)
        addDataSourceProperty("currentSchema", "tp")
        maximumPoolSize = 8
        minimumIdle = 2
        connectionTimeout = 10_000
        validationTimeout = 1000
        initializationFailTimeout = -1
    }
    HikariDataSource(config).also { source ->
        Runtime.getRuntime().addShutdownHook(Thread { source.close() })
    }
}

fun connection(): Connection = pool.connection

fun Connection.query(sql: String, vararg args: Any): PreparedStatement =
    prepareStatement(sql).also { statement -> args.forEachIndexed { index, value -> statement.setObject(index + 1, value) } }

fun Connection.change(sql: String, vararg args: Any) = query(sql, *args).use { it.executeUpdate() }

fun <T> Connection.rows(sql: String, vararg args: Any, read: (ResultSet) -> T): List<T> =
    query(sql, *args).use { statement -> statement.executeQuery().use { result ->
        buildList { while (result.next()) add(read(result)) }
    } }

fun <T> transaction(action: Connection.() -> T): T = connection().use {
    it.autoCommit = false
    val value = it.action()
    it.commit()
    value
}

private fun Connection.runScript(path: String) {
    val script = requireNotNull(Quote::class.java.getResourceAsStream(path)) { "Missing $path" }
        .bufferedReader().use { it.readText() }
    createStatement().use { it.execute(script) }
}

internal fun Connection.initializeSchema() {
    val legacy = rows("""select to_regclass('public.bot_cursor') is not null
        and to_regclass('public.watches') is not null
        and to_regclass('public.prices') is not null""") { it.getBoolean(1) }.single()
    if (legacy) runScript("/ddl/move_to_tp.sql")
    runScript("/ddl/schema.sql")
}

fun initialize() = transaction { initializeSchema() }

internal fun Connection.stockId(symbol: String): Int {
    val market = requireNotNull(Market.fromSymbol(symbol)).name
    val ticker = symbol.substringAfter(':')
    fun find() = rows("select id from stocks where market=? and symbol=?", market, ticker) {
        it.getInt(1)
    }.singleOrNull()
    return find() ?: rows("""insert into stocks(market, symbol) values (?, ?)
        on conflict (market, symbol) do nothing returning id""", market, ticker) {
        it.getInt(1)
    }.singleOrNull() ?: checkNotNull(find())
}

internal fun Connection.latestPrices(market: Market) = rows("""
    select w.symbol, (select max(p.ts) from prices p where p.stock_id=s.id)
    from (select distinct symbol from watches where symbol like ?) w
    left join stocks s on w.symbol = s.market || ':' || s.symbol
    order by w.symbol""", market.symbol("%")) {
    it.getString(1) to it.getObject(2, java.lang.Long::class.java)?.toLong()
}

internal fun Connection.save(stockId: Int, quotes: List<Quote>) {
    if (quotes.isEmpty()) return
    prepareStatement("insert into prices(stock_id, ts, price) values (?,?,?) on conflict do nothing").use { insert ->
        for (quote in quotes) {
            insert.setInt(1, stockId)
            insert.setLong(2, quote.end)
            insert.setBigDecimal(3, quote.price)
            insert.addBatch()
        }
        insert.executeBatch()
    }
}

data class Watch(val days: Int, val threshold: BigDecimal, val checked: Long, val anchor: Quote?)

private data class PriceWindow(val current: Quote, val low: BigDecimal?, val high: BigDecimal?)

internal fun Connection.evaluate(symbol: String, stockId: Int, recovering: Boolean): Boolean {
    var triggered = false
    val watches = rows("select days,threshold,checked,alert_ts,alert_price from watches where symbol=? for update", symbol) {
        Watch(it.getInt(1), it.getBigDecimal(2), it.getLong(3), it.getBigDecimal(5)?.let { price -> Quote(it.getLong(4), price) })
    }
    for (watch in watches) {
        // On first activation evaluate the latest close. Subsequently catch up in market-time order.
        val windows = rows("""select p.ts, p.price, bounds.low, bounds.high
            from prices p cross join lateral (
                select min(b.price) as low, max(b.price) as high from prices b
                where b.stock_id=p.stock_id and b.ts between p.ts-? and p.ts-300
            ) bounds
            where p.stock_id=? and p.ts > ? and
                (? or p.ts=(select max(ts) from prices where stock_id=?))
            order by p.ts""", watch.days * 86400L, stockId, watch.checked, !recovering && watch.checked != 0L, stockId) {
            PriceWindow(Quote(it.getLong(1), it.getBigDecimal(2)), it.getBigDecimal(3), it.getBigDecimal(4))
        }
        var anchor = watch.anchor
        for ((current, low, high) in windows) {
            val previous = anchor
            val activeAnchor = previous?.takeIf { current.end - it.end <= watch.days * 86400L }
            val base = if (activeAnchor != null) {
                if (current.end - activeAnchor.end < 300) continue
                activeAnchor.price
            } else {
                // Both extrema can qualify. Use the larger relative move and send one message.
                listOfNotNull(low, high).maxWithOrNull { a, b ->
                    ((current.price - a).abs() * b).compareTo((current.price - b).abs() * a)
                } ?: continue
            }
            if ((current.price - base).abs() * BigDecimal(100) <= base * watch.threshold) continue
            triggered = true
            if (!recovering) {
                val reference = activeAnchor ?: rows("""select ts from prices where stock_id=? and price=?
                    and ts between ? and ? order by ts desc limit 1""", stockId, base,
                    current.end - watch.days * 86400L, current.end - 300) { Quote(it.getLong(1), base) }.single()
                enqueueMovement(stockId, symbol, current, reference)
            }
            anchor = current
        }
        if (anchor != null && anchor != watch.anchor) {
            change("update watches set alert_ts=?, alert_price=? where symbol=? and days=?",
                anchor.end, anchor.price, symbol, watch.days)
        }
        if (windows.isNotEmpty()) change("update watches set checked=? where symbol=? and days=?",
            windows.last().current.end, symbol, watch.days)
    }
    return triggered
}

private val moscowZone = ZoneId.of("Europe/Moscow")
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val dateTimeFormat = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")

private fun Connection.enqueueMovement(stockId: Int, symbol: String, current: Quote, reference: Quote) {
    val delta = current.price - reference.price
    val pct = (delta.abs() * BigDecimal(100)).divide(reference.price, 2, RoundingMode.HALF_UP)
    val arrow = if (delta.signum() > 0) "↑" else "↓"
    val currency = when (Market.fromSymbol(symbol)) {
        Market.MOEX -> " ₽"
        Market.US -> " USD"
        null -> ""
    }
    val start = Instant.ofEpochSecond(reference.end).atZone(moscowZone)
    val end = Instant.ofEpochSecond(current.end).atZone(moscowZone)
    val timeFormat = if (start.toLocalDate() == end.toLocalDate()) clockFormat else dateTimeFormat
    val minutes = (current.end - reference.end) / 60
    val duration = buildList {
        if (minutes >= 1440) add("${minutes / 1440} д")
        if (minutes / 60 % 24 > 0) add("${minutes / 60 % 24} ч")
        if (minutes % 60 > 0) add("${minutes % 60} мин")
    }.joinToString(" ")
    fun quote(price: BigDecimal) = price.toPlainString().replace('.', ',') + currency
    val move = "$arrow ${pct.toPlainString().replace('.', ',')}% за $duration"
    val prices = "${quote(reference.price)} (${start.format(timeFormat)}) → ${quote(current.price)} (${end.format(timeFormat)}) МСК"
    change("insert into messages(stock_id, body) values (?, ?)", stockId, "$move\n$prices")
}
