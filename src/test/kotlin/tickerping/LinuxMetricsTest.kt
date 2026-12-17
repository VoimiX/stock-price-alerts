package tickerping

import kotlin.test.*
import tickerping.health.LinuxSample
import tickerping.health.ResourceAverage
import tickerping.health.ResourceAverages
import tickerping.telegram.formatLinuxMetrics

class LinuxMetricsTest {
    private val before = LinuxSample(0L, emptyMap(), mapOf("pswpin" to 10L, "pswpout" to 20L),
        listOf(10L, 0, 0, 70, 20, 0, 0, 0))
    private val after = LinuxSample(5_000_000_000L,
        mapOf("MemTotal" to 500000L, "MemAvailable" to 200000L, "SwapTotal" to 1000000L, "SwapFree" to 750000L),
        mapOf("pswpin" to 15L, "pswpout" to 30L), listOf(30L, 0, 0, 100, 70, 0, 0, 0))

    @Test
    fun usesAvailableMemoryAndElapsedTime() {
        val values = after.metrics(before, 4096L)
        assertEquals(307200000L, values["ramUsedBytes"])
        assertEquals(256000000L, values["swapUsedBytes"])
        assertEquals(4096L, values["swapInBytesPerSecond"])
        assertEquals(8192L, values["swapOutBytesPerSecond"])
        assertEquals(50.0, values["ioWaitPercent"])
        val report = formatLinuxMetrics(values)
        assertContains(report, "RAM · 307 МБ из 512 МБ (60,0%)")
        assertContains(report, "SWAP · 256 МБ из 1024 МБ (25,0%)")
        assertContains(report, "Swap In · 4,1 КБ/с")
        assertContains(report, "Swap Out · 8,2 КБ/с")
        assertContains(report, "I/O Wait · 50,0%")
    }

    @Test
    fun roundsTwoHourAveragesToOneDecimal() {
        val averages = ResourceAverages(0L, ResourceAverage(1.158, 120),
            ResourceAverage(4.274583359062672, 120), ResourceAverage(323133508.26666665, 120))
        val report = formatLinuxMetrics(mapOf("ramTotalBytes" to 568819712L), averages)
        assertContains(report, "CPU · приложение 1,2%, окружение 4,3%\nRAM · 323 МБ (56,8%)")
    }

    @Test
    fun handlesMissingCountersAndDisabledSwap() {
        assertNull(after.metrics(null, 4096L)["ioWaitPercent"])
        assertNull(after.metrics(before, null)["swapInBytesPerSecond"])
        assertNull(before.metrics(after, 4096L)["swapOutBytesPerSecond"])
        val noSwap = after.copy(memory = mapOf("SwapTotal" to 0L, "SwapFree" to 0L))
        assertContains(formatLinuxMetrics(noSwap.metrics(null, null)), "SWAP · отключён")
        assertContains(formatLinuxMetrics(emptyMap<String, Long>()), "I/O Wait · нет данных")
    }

    @Test
    fun handlesCounterResetAndIdleSwap() {
        val reset = after.copy(cpu = listOf(50L, 0, 0, 100, 0, 0, 0, 0),
            pages = mapOf("pswpin" to 10L, "pswpout" to 1L))
        val values = reset.metrics(before, 4096L)
        assertNull(values["ioWaitPercent"])
        assertNull(values["swapOutBytesPerSecond"])
        assertEquals(0L, values["swapInBytesPerSecond"])
    }
}
