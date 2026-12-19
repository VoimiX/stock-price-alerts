package tickerping.persistence

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.math.BigDecimal
import java.sql.*
import tickerping.alert.AlertEngine
import tickerping.alert.AlertRule
import tickerping.alert.MIN_INTERVAL_SECONDS
import tickerping.alert.PriceWindow
import tickerping.config.appConfig
import tickerping.market.Market
import tickerping.market.Quote
import tickerping.notification.enqueueMovement

private val pool by lazy {
    val config = HikariConfig().apply {
        poolName = "TickerPing"
        jdbcUrl = appConfig.database.url
        username = "tickerping"
        password = appConfig.database.password
        addDataSourceProperty("ApplicationName", poolName)
        addDataSourceProperty("currentSchema", "tp")
        maximumPoolSize = 8
        minimumIdle = 2
        connectionTimeout = 10_000
        validationTimeout = 1000
        initializationFailTimeout = -1
    }
    HikariDataSource(config)
}

internal fun activeConnections() = pool.hikariPoolMXBean.activeConnections

internal fun closeDatabase() = pool.close()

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
    prepareStatement("""insert into prices(stock_id, ts, price, open_price, turnover) values (?,?,?,?,?)
        on conflict(stock_id, ts) do update set turnover=excluded.turnover,
        open_price=coalesce(prices.open_price, excluded.open_price)
        where prices.turnover is null and excluded.turnover is not null""").use { insert ->
        for (quote in quotes) {
            insert.setInt(1, stockId)
            insert.setLong(2, quote.end)
            insert.setBigDecimal(3, quote.price)
            insert.setBigDecimal(4, quote.open)
            insert.setBigDecimal(5, quote.turnover)
            insert.addBatch()
        }
        insert.executeBatch()
    }
}

data class Watch(val days: Int, val threshold: BigDecimal, val checked: Long, val anchor: Quote?)

internal fun Connection.evaluate(symbol: String, stockId: Int, recovering: Boolean): Boolean {
    var triggered = false
    val watches = rows("select days,threshold,checked,alert_ts,alert_price from watches where symbol=? for update", symbol) {
        Watch(it.getInt(1), it.getBigDecimal(2), it.getLong(3), it.getBigDecimal(5)?.let { price -> Quote(it.getLong(4), price) })
    }
    for (watch in watches) {
        val rule = AlertRule(watch.days, watch.threshold)
        // On first activation evaluate the latest close. Subsequently catch up in market-time order.
        val windows = rows("""select p.ts, p.price, bounds.low, bounds.high
            from prices p cross join lateral (
                select min(b.price) as low, max(b.price) as high from prices b
                where b.stock_id=p.stock_id and b.ts between p.ts-? and p.ts-?
            ) bounds
            where p.stock_id=? and p.ts > ? and
                (? or p.ts=(select max(ts) from prices where stock_id=?))
            order by p.ts""", rule.windowSeconds, MIN_INTERVAL_SECONDS, stockId, watch.checked, !recovering && watch.checked != 0L, stockId) {
            PriceWindow(Quote(it.getLong(1), it.getBigDecimal(2)), it.getBigDecimal(3), it.getBigDecimal(4))
        }
        var anchor = watch.anchor
        for (window in windows) {
            val (base, activeAnchor) = AlertEngine.evaluate(rule, window, anchor) ?: continue
            val current = window.current
            triggered = true
            if (!recovering) {
                val reference = activeAnchor ?: rows("""select ts from prices where stock_id=? and price=?
                    and ts between ? and ? order by ts desc limit 1""", stockId, base,
                    current.end - rule.windowSeconds, current.end - MIN_INTERVAL_SECONDS) { Quote(it.getLong(1), base) }.single()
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
