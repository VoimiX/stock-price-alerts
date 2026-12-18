package tickerping.persistence

import java.time.Duration
import java.time.Instant
import tickerping.config.appConfig
import tickerping.ranking.TopPeriod
import tickerping.scheduler.jobs
import tickerping.scheduler.loop

internal fun cleanupPrices(now: Instant, days: Int) {
    require(days >= TopPeriod.MONTH.days)
    val cutoff = now.epochSecond - days * 86400L
    // Include inactive stocks. Each delete uses the (stock_id, ts) key and commits separately.
    val ids = transaction { rows("select id from stocks order by id") { it.getInt(1) } }
    for (id in ids) {
        if (jobs.stopping) return
        transaction { change("delete from prices where stock_id=? and ts<?", id, cutoff) }
    }
}

internal fun startPriceCleanup() {
    val days = appConfig.monitoring.retentionDays
    loop("price-cleanup", Duration.ofDays(1).toMillis(), timeoutSeconds = Duration.ofHours(25).seconds,
        retryDelay = Duration.ofMinutes(5).toMillis()) {
        transaction { change("delete from admin_login_failures where attempted_at < now() - interval '30 days'") }
        transaction { change("delete from user_activity where event_at < now() - interval '30 days'") }
        cleanupPrices(Instant.now(), days)
        transaction { change("delete from gateway_receipts where processed_at < now() - interval '2 days'") }
    }
}
