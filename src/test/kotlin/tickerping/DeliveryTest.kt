package tickerping

import kotlin.test.*
import tickerping.http.ApiFailure
import tickerping.http.json
import tickerping.notification.deliverNext
import tickerping.persistence.change
import tickerping.persistence.rows
import tickerping.persistence.transaction

class DeliveryTest : PostgresTest() {
    private fun enqueuePair() = transaction {
        change("insert into messages(body) values ('first'), ('second')")
    }

    @Test
    fun rateLimitPausesQueueUntilRetryAfter() {
        enqueuePair()
        deliverNext {
            assertEquals("first", it.body)
            throw ApiFailure.from(json.readTree("""{"error_code":429,"parameters":{"retry_after":120}}"""), 429)
        }
        deliverNext { fail("Queue must wait for retry_after") }
        transaction {
            val delay = rows("""select extract(epoch from next_attempt_at-now())
                from message_delivery where attempts=1 and last_error='HTTP 429'""") { it.getDouble(1) }.single()
            assertTrue(delay in 110.0..120.0)
            change("update message_delivery set next_attempt_at=now() - interval '1 second'")
        }
        val sent = mutableListOf<String>()
        repeat(3) { deliverNext { sent.add(it.body) } }
        assertEquals(listOf("first", "second"), sent)
        assertTrue(messages().isEmpty())
    }

    @Test
    fun badRequestDoesNotBlockNextMessage() {
        enqueuePair()
        deliverNext {
            assertEquals("first", it.body)
            throw ApiFailure(400, null)
        }
        val sent = mutableListOf<String>()
        repeat(2) { deliverNext { sent.add(it.body) } }
        assertEquals(listOf("second"), sent)
        assertEquals(listOf("first"), messages())
        assertEquals(listOf(1), transaction {
            rows("select attempts from message_delivery where last_error='HTTP 400' and next_attempt_at is null") {
                it.getInt(1)
            }
        })
    }
}
