package tickerping.monitoring

import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tickerping.market.Market
import tickerping.persistence.change
import tickerping.persistence.rows

private val outageTime = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Moscow"))
private const val OUTAGE_SECONDS = 15 * 60L

internal data class MarketOutage(val started: Long, val notified: Boolean) {
    fun notice(market: Market, available: Boolean, now: Long): String? {
        val elapsed = now - started
        val since = outageTime.format(Instant.ofEpochSecond(started))
        return when {
            available && notified -> "$market · Получение котировок восстановлено. Перерыв — ${elapsed / 60} мин."
            !available && !notified && elapsed >= OUTAGE_SECONDS ->
                "$market · Не удаётся получить котировки с $since МСК. Сообщу о восстановлении."
            else -> null
        }
    }
}

// Commit the notification and its deduplication state together.
internal fun Connection.recordAvailability(market: Market, available: Boolean, now: Long) {
    if (!available) {
        change("insert into market_outages(market,started) values (?,?) on conflict do nothing", market.name, now)
    }
    val outage = rows("select started,notified from market_outages where market=? for update", market.name) {
        MarketOutage(it.getLong(1), it.getBoolean(2))
    }.singleOrNull() ?: return
    val notice = outage.notice(market, available, now)
    if (available) {
        change("delete from market_outages where market=?", market.name)
    } else if (notice != null) {
        change("update market_outages set notified=true where market=?", market.name)
    }
    if (notice != null) change("insert into messages(body) values (?)", notice)
}
