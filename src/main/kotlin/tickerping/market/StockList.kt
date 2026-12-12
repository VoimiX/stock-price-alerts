package tickerping.market

import java.sql.Connection
import tickerping.config.defaultDailyThreshold
import tickerping.http.json
import tickerping.market.moex.MoexStockList
import tickerping.market.us.UsStockList
import tickerping.persistence.change
import tickerping.persistence.transaction

internal abstract class StockList(val market: Market, private val resource: String) {
    fun loadTickers(): Set<String> {
        val stream = requireNotNull(javaClass.getResourceAsStream(resource)) { "Missing $resource" }
        val tickers = stream.use { json.readTree(it).required("tickers") }
        require(tickers.isArray && !tickers.isEmpty)
        val symbols = tickers.map { ticker ->
            val symbol = ticker.asText()
            require(ticker.isTextual && symbol.matches(Regex("[A-Z][A-Z0-9.-]{0,15}"))) { "Invalid ticker in $resource" }
            market.symbol(symbol)
        }.toSet()
        require(symbols.size == tickers.size()) { "Duplicate ticker in $resource" }
        return symbols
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

private fun Connection.syncCompanyNames() {
    val stream = requireNotNull(StockList::class.java.getResourceAsStream("/universe/names.json"))
    val names = stream.use { json.readTree(it) }
    prepareStatement("""insert into stocks(market,symbol,name) values (?,?,?)
        on conflict(market,symbol) do update set name=excluded.name
        where stocks.name is distinct from excluded.name""").use { statement ->
        for ((key, name) in names.fields()) {
            val market = requireNotNull(Market.fromSymbol(key))
            statement.setString(1, market.name)
            statement.setString(2, key.substringAfter(':'))
            statement.setString(3, name.asText())
            statement.addBatch()
        }
        statement.executeBatch()
    }
}

fun syncStockLists() {
    val stockLists = listOf(MoexStockList(), UsStockList())
    transaction {
        syncCompanyNames()
        for (stockList in stockLists.filter { it.market in Market.enabled }) replaceStockList(stockList.market, stockList.loadTickers())
    }
}
