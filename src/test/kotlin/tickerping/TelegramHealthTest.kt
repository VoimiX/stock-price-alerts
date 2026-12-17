package tickerping

import kotlin.test.Test
import kotlin.test.assertContains
import tickerping.health.DatabaseStorage
import tickerping.health.HealthState
import tickerping.telegram.formatHealth

class TelegramHealthTest {
    @Test
    fun rendersStatusIconsAndPreservesDatabaseLatencyAndMarketOverride() {
        fun render(count: Long?) = formatHealth(mapOf(
            "uptimeSeconds" to 10L,
            "status" to HealthState.DEGRADED,
            "database" to mapOf("status" to HealthState.UP, "checkMs" to 2,
                "storage" to DatabaseStorage(100, 50, 20, count, "2026-12-17T20:00:00Z")),
            "workers" to mapOf(
                "telegram" to mapOf("status" to HealthState.STARTING),
                "prices-MOEX" to mapOf("status" to HealthState.UP)
            ),
            "markets" to mapOf("MOEX" to mapOf("status" to HealthState.DOWN)),
            "topCache" to emptyMap<String, Any>(),
            "resources" to emptyMap<String, Any>()
        ))
        val text = render(1695292L)
        assertContains(text, "Котировок · ≈ 1 695 292")
        assertContains(render(0), "Котировок · ≈ 0")
        assertContains(render(null), "Котировок · нет данных")
        assertContains(text, "TickerPing · ⚠️")
        assertContains(text, "PostgreSQL · ✅ · 2 мс")
        assertContains(text, "Telegram · ⏳")
        assertContains(text, "MOEX · ❌")
    }
}
