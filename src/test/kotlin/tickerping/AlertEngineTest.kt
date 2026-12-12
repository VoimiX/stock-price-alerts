package tickerping

import kotlin.test.*
import tickerping.alert.AlertEngine
import tickerping.alert.AlertRule
import tickerping.alert.PriceWindow
import tickerping.market.Quote

class AlertEngineTest {
    private val rule = AlertRule(1, "2".toBigDecimal())
    private val anchor = Quote(0, "100".toBigDecimal())
    private fun signal(seconds: Long, price: String) = AlertEngine.evaluate(rule,
        PriceWindow(Quote(seconds, price.toBigDecimal()), "90".toBigDecimal(), null), anchor)

    @Test
    fun strictThresholdAndInclusiveTimeBounds() {
        assertNull(signal(299, "110"))
        assertNull(signal(300, "102"))
        assertNull(signal(300, "98"))
        assertEquals(anchor, signal(300, "102.01")?.anchor)
        assertEquals(anchor, signal(86400, "97.99")?.anchor)
        assertEquals("90".toBigDecimal(), signal(86401, "100")?.base)
    }

    @Test
    fun chooseLargestRelativeMove() {
        val window = PriceWindow(anchor, "90".toBigDecimal(), "111".toBigDecimal())
        assertEquals(window.low, AlertEngine.evaluate(rule, window, null)?.base)
        assertNull(AlertEngine.evaluate(rule, PriceWindow(anchor, null, null), null))
    }
}
