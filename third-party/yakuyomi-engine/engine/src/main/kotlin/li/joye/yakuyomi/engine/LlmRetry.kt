package li.joye.yakuyomi.engine

import kotlinx.coroutines.delay
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.atomic.AtomicLong

internal class LlmHttpException(
    val status: Int,
    val retryAfter: String?,
    body: String,
) : IOException("HTTP $status ${body.take(300)}")

/** Bounded retries for one OpenAI-compatible translation endpoint. */
internal class LlmRetry(
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val rateLimitUntil = AtomicLong()

    suspend fun <T> run(request: suspend () -> T): T {
        for (attempt in 0..2) {
            val remaining = rateLimitUntil.get() - nowMs()
            if (remaining > MAX_WAIT_MS) throw LlmHttpException(429, null, "Retry-After still in effect")
            if (remaining > 0) wait(remaining)
            try {
                return request()
            } catch (error: IOException) {
                val fallback = 500L shl attempt
                val pause = when (error) {
                    is LlmHttpException -> {
                        if (error.status != 408 && error.status != 429 && error.status !in 500..599) throw error
                        val retryAfter = parseRetryAfter(error.retryAfter) ?: fallback
                        if (error.status == 429) {
                            rateLimitUntil.accumulateAndGet(nowMs() + retryAfter, ::maxOf)
                        }
                        retryAfter
                    }
                    is ConnectException, is UnknownHostException, is SocketTimeoutException -> fallback
                    else -> throw error
                }
                if (attempt == 2 || pause > MAX_WAIT_MS) throw error
                wait(pause)
            }
        }
        error("Unreachable retry state")
    }

    private fun parseRetryAfter(value: String?): Long? {
        val header = value?.trim()?.takeIf(String::isNotEmpty) ?: return null
        header.toLongOrNull()?.let { seconds ->
            return seconds.coerceIn(0, Long.MAX_VALUE / 2000) * 1000
        }
        return try {
            (ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMs())
                .coerceAtLeast(0L)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    companion object {
        private const val MAX_WAIT_MS = 15_000L
    }
}
