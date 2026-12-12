package tickerping

import java.time.Duration
import java.time.Instant

internal fun priceRetentionDays(value: String?): Int {
    if (value == null) return 45
    val days = value.trim().toIntOrNull()
    require(days != null && days >= TopPeriod.MONTH.days) {
        "PRICE_RETENTION_DAYS must be an integer of at least ${TopPeriod.MONTH.days}"
    }
    return days
}

internal fun cleanupPrices(now: Instant, days: Int) {
    require(days >= TopPeriod.MONTH.days)
    val cutoff = now.epochSecond - days * 86400L
    // Include inactive stocks. Each delete uses the (stock_id, ts) key and commits separately.
    val ids = transaction { rows("select id from stocks order by id") { it.getInt(1) } }
    for (id in ids) {
        transaction { change("delete from prices where stock_id=? and ts<?", id, cutoff) }
    }
}

internal fun startPriceCleanup() {
    val days = priceRetentionDays(System.getenv("PRICE_RETENTION_DAYS"))
    loop("price-cleanup", Duration.ofDays(1).toMillis(), timeoutSeconds = Duration.ofHours(25).seconds,
        retryDelay = Duration.ofMinutes(5).toMillis()) {
        cleanupPrices(Instant.now(), days)
    }
}
