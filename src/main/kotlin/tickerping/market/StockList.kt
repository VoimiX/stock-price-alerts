package tickerping.market

import java.nio.file.Files
import java.sql.Connection
import tickerping.config.appConfig
import tickerping.config.defaultDailyThreshold
import tickerping.http.json
import tickerping.market.moex.MoexStockList
import tickerping.market.us.UsStockList
import tickerping.persistence.change
import tickerping.persistence.transaction

internal abstract class StockList(val market: Market, private val fileName: String) {
    fun loadStocks(): Map<String, String> {
        val resource = appConfig.monitoring.stockDir.resolve(fileName)
        val stream = Files.newInputStream(resource)
        val stocks = stream.use { json.readTree(it).required("stocks") }
        require(stocks.isArray && !stocks.isEmpty) { "Empty or invalid stock list in $resource" }
        val names = mutableMapOf<String, String>()
        for (stock in stocks) {
            val ticker = stock.required("ticker").textValue()
            val name = stock.required("name").textValue()
            require(ticker != null && Market.fromSymbol(market.symbol(ticker)) == market) { "Invalid ticker in $resource" }
            require(!name.isNullOrBlank()) { "Missing name for $ticker in $resource" }
            require(names.put(ticker, name) == null) { "Duplicate ticker $ticker in $resource" }
        }
        return names
    }
}

internal fun Connection.replaceStockList(market: Market, symbols: Set<String>) {
    require(symbols.isNotEmpty())
    val array = createArrayOf("text", symbols.toTypedArray())
    try {
        change("delete from watches where automatic and symbol like ? and not(symbol=any(?))", market.symbol("%"), array)
        change("""insert into watches(symbol, days, threshold, automatic)
            select s, 1, ?, true from unnest(?::text[]) as s
            where not exists (select 1 from muted where symbol=s)
            on conflict(symbol,days) do nothing""", defaultDailyThreshold.toBigDecimal(), array)
    } finally { array.free() }
}

private fun Connection.syncCompanyNames(market: Market, stocks: Map<String, String>) {
    prepareStatement("""insert into stocks(market,symbol,name) values (?,?,?)
        on conflict(market,symbol) do update set name=excluded.name
        where stocks.name is distinct from excluded.name""").use { statement ->
        for ((ticker, name) in stocks) {
            statement.setString(1, market.name)
            statement.setString(2, ticker)
            statement.setString(3, name)
            statement.addBatch()
        }
        statement.executeBatch()
    }
}

fun syncStockLists() {
    val lists = listOf(MoexStockList(), UsStockList()).associate { it.market to it.loadStocks() }
    transaction {
        for ((market, stocks) in lists) {
            syncCompanyNames(market, stocks)
            if (market in Market.enabled) {
                replaceStockList(market, stocks.keys.mapTo(mutableSetOf(), market::symbol))
            }
        }
    }
}
