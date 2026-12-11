package tickerping

import java.io.IOException
import java.time.Clock
import java.time.Instant

internal class MoexCircuit(private val clock: Clock = Clock.systemUTC()) {
    private val delays = longArrayOf(60, 120, 300, 600, 900)
    private var step = 0
    private var failures = 0

    @Volatile
    var nextProbe: Instant? = null
        private set

    // Only the monitor thread runs the probe, before starting any parallel work.
    fun canPoll(probe: () -> Unit): Boolean {
        val due = nextProbe ?: return true
        if (clock.instant() < due) return false
        try {
            probe()
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            pause(e)
            return false
        }
        failures = 0
        step = 0
        nextProbe = null
        println("MOEX: связь восстановлена")
        return true
    }

    @Synchronized
    fun success() {
        if (nextProbe == null) failures = 0
    }

    @Synchronized
    fun failure(error: Exception) {
        if (nextProbe != null) return
        val code = (error as? ApiFailure)?.code
        if (code == 429) {
            pause(error)
        } else if (error is IOException && (code == null || code == 408 || code >= 500)) {
            if (++failures >= 4) pause(error)
        } else {
            failures = 0
        }
    }

    private fun pause(error: Exception) {
        val seconds = maxOf(delays[step], (error as? ApiFailure)?.retryAfter ?: 0L)
        step = minOf(step + 1, delays.lastIndex)
        nextProbe = clock.instant().plusSeconds(seconds)
        System.err.println("MOEX: опрос приостановлен на $seconds с, причина: ${error.javaClass.simpleName}")
    }
}
