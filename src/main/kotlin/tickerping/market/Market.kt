package tickerping.market

import tickerping.config.appConfig

internal enum class Market {
    MOEX, US;

    fun symbol(ticker: String): String = "$name:$ticker"

    fun chartUrl(ticker: String): String = when (this) {
        MOEX -> "https://www.tbank-online.com/invest/stocks/$ticker/"
        US -> "https://finance.yahoo.com/chart/${ticker.replace('.', '-')}/"
    }

    companion object {
        val enabled: Set<Market> get() = appConfig.monitoring.markets

        private val tickerPattern = Regex("[A-Z][A-Z0-9.-]{0,15}")

        fun fromSymbol(symbol: String): Market? {
            val ticker = symbol.substringAfter(':', "")
            if (!tickerPattern.matches(ticker)) return null
            return entries.find { it.name == symbol.substringBefore(':') }
        }
    }
}
