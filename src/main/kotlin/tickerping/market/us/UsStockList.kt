package tickerping.market.us

import tickerping.market.Market
import tickerping.market.StockList

internal class UsStockList : StockList(Market.US, "us.json")
