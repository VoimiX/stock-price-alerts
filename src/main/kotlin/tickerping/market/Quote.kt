package tickerping.market

import java.math.BigDecimal

data class Quote(val end: Long, val price: BigDecimal, val open: BigDecimal? = null, val turnover: BigDecimal? = null)
