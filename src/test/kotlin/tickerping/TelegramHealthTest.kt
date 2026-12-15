package tickerping

import kotlin.test.Test
import kotlin.test.assertContains
import tickerping.health.HealthState
import tickerping.telegram.formatHealth

class TelegramHealthTest {
    @Test
    fun rendersStatusIconsAndPreservesDatabaseLatencyAndMarketOverride() {
        val text = formatHealth(mapOf(
            "uptimeSeconds" to 10L,
            "status" to HealthState.DEGRADED,
            "database" to mapOf("status" to HealthState.UP, "checkMs" to 2),
            "workers" to mapOf(
                "telegram" to mapOf("status" to HealthState.STARTING),
                "prices-MOEX" to mapOf("status" to HealthState.UP)
            ),
            "markets" to mapOf("MOEX" to mapOf("status" to HealthState.DOWN)),
            "topCache" to emptyMap<String, Any>(),
            "resources" to emptyMap<String, Any>()
        ))
        assertContains(text, "TickerPing · ⚠️")
        assertContains(text, "PostgreSQL · ✅ · 2 мс")
        assertContains(text, "Telegram · ⏳")
        assertContains(text, "MOEX · ❌")
    }
}
