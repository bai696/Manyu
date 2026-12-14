package eu.kanade.tachiyomi.ui.reader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal suspend fun <T : Any> recoverReaderOpening(
    timeout: Duration = 8.seconds,
    load: suspend (refresh: Boolean) -> T,
): T {
    return withTimeoutOrNull(timeout) {
        try {
            load(false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            load(true)
        } catch (_: LinkageError) {
            currentCoroutineContext().ensureActive()
            load(true)
        }
    } ?: throw IOException("Opening chapter timed out")
}
