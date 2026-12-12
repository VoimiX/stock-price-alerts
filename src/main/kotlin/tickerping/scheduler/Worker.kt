package tickerping.scheduler

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import tickerping.health.WorkerPulse
import tickerping.health.workers
import tickerping.logging.correlated
import tickerping.logging.log

internal class WorkerGroup {
    private val stop = CountDownLatch(1)
    private val threads = mutableListOf<Thread>()
    private var polling: Thread? = null
    val stopping get() = stop.count == 0L

    @Synchronized
    fun launch(name: String, action: () -> Unit) {
        check(!stopping)
        threads += thread(name = name, start = false) {
            try {
                action()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }.also { it.start() }
    }

    // Only interrupt getUpdates immediately. In-flight database writes get a grace period.
    fun <T> poll(action: () -> T): T {
        synchronized(this) {
            if (stopping) throw InterruptedException()
            polling = Thread.currentThread()
        }
        return try {
            action()
        } finally {
            synchronized(this) { polling = null }
        }
    }

    fun waitForStop(ms: Long) = stop.await(ms, TimeUnit.MILLISECONDS)

    @Synchronized
    fun requestStop() {
        stop.countDown()
        polling?.interrupt()
    }

    fun awaitStop(grace: Duration) {
        val deadline = System.nanoTime() + grace.toNanos()
        val active = synchronized(this) { threads.toList() }
        for (worker in active) {
            val left = deadline - System.nanoTime()
            if (left > 0) TimeUnit.NANOSECONDS.timedJoin(worker, left)
        }
        active.filter { it.isAlive }.forEach { it.interrupt() }
    }
}

internal val jobs = WorkerGroup()

internal fun loop(
    name: String,
    delay: Long,
    timeoutSeconds: Long = 90,
    retryDelay: Long = 5000,
    action: () -> Unit
) {
    val started = Instant.now().epochSecond
    workers[name] = WorkerPulse(started, timeoutSeconds)
    jobs.launch(name) {
        while (!jobs.stopping) {
            val pause = correlated {
                try {
                    action()
                    workers[name] = WorkerPulse(started, timeoutSeconds, Instant.now().epochSecond)
                    delay
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    workers.computeIfPresent(name) { _, pulse ->
                        pulse.copy(consecutiveErrors = pulse.consecutiveErrors + 1)
                    }
                    log.error("Сбой задачи $name", e)
                    retryDelay
                }
            }
            if (jobs.waitForStop(pause)) break
        }
    }
}
