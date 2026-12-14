package li.joye.yakuyomi.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class LlmRetryTest {
    @Test
    fun `honors seconds and HTTP dates before sending again`() = runBlocking {
        var count = 0
        var now = 1_800_000_000_000L
        val waits = mutableListOf<Long>()
        val retry = LlmRetry(wait = { waits += it; now += it }, nowMs = { now })
        val result = retry.run {
            when (++count) {
                1 -> throw LlmHttpException(429, "2", "")
                2 -> {
                    val date = Instant.ofEpochMilli(now + 3000).atZone(ZoneOffset.UTC)
                    throw LlmHttpException(503, DateTimeFormatter.RFC_1123_DATE_TIME.format(date), "")
                }
                else -> "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(listOf(2000L, 3000L), waits)
        assertEquals(3, count)
    }

    @Test
    fun `bounds offline and socket timeout retries and recovers on a later call`() = runBlocking {
        var count = 0
        val waits = mutableListOf<Long>()
        val retry = LlmRetry(wait = { waits += it })
        val error = assertThrows(UnknownHostException::class.java) {
            runBlocking {
                retry.run {
                    if (++count == 1) throw SocketTimeoutException()
                    throw UnknownHostException()
                }
            }
        }
        assertEquals(UnknownHostException::class.java, error.javaClass)
        assertEquals(3, count)
        assertEquals(listOf(500L, 1000L), waits)
        assertEquals("restored", retry.run { "restored" })
    }

    @Test
    fun `long rate limit blocks another page without sending a request`() = runBlocking {
        var now = 1_800_000_000_000L
        var attempts = 0
        val retry = LlmRetry(wait = { error("Unexpected wait") }, nowMs = { now })
        assertThrows(LlmHttpException::class.java) {
            runBlocking { retry.run { attempts++; throw LlmHttpException(429, "45", "") } }
        }
        val blocked = assertThrows(LlmHttpException::class.java) {
            runBlocking { retry.run { attempts++ } }
        }
        assertEquals(429, blocked.status)
        assertEquals(1, attempts)
        now += 45_000
        retry.run { attempts++ }
        assertEquals(2, attempts)
    }

    @Test
    fun `payment errors and cancelled requests never retry`() = runBlocking {
        val retry = LlmRetry(wait = { error("Unexpected wait") })
        var attempts = 0
        assertThrows(LlmHttpException::class.java) {
            runBlocking { retry.run { attempts++; throw LlmHttpException(402, null, "") } }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { retry.run { attempts++; throw CancellationException() } }
        }
        assertEquals(2, attempts)
    }
}
