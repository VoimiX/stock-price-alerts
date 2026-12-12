package tickerping

import java.time.Instant
import kotlin.concurrent.thread

internal fun loop(
    name: String,
    delay: Long,
    timeoutSeconds: Long = 90,
    retryDelay: Long = 5000,
    action: () -> Unit
): Thread {
    val started = Instant.now().epochSecond
    workers[name] = WorkerPulse(started, timeoutSeconds)
    return thread(name = name) {
        while (true) {
            correlated {
                try {
                    action()
                    workers[name] = WorkerPulse(started, timeoutSeconds, Instant.now().epochSecond)
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                    return@thread
                } catch (e: Exception) {
                    workers.computeIfPresent(name) { _, pulse ->
                        pulse.copy(consecutiveErrors = pulse.consecutiveErrors + 1)
                    }
                    log.error("Сбой задачи $name", e)
                    Thread.sleep(retryDelay)
                }
            }
        }
    }
}
