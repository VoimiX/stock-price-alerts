package tickerping.market.moex

import tickerping.market.Market
import tickerping.market.StockList

internal class MoexStockList : StockList(Market.MOEX, "/universe/moex.json")
