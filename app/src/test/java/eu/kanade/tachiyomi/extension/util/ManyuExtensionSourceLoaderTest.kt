package eu.kanade.tachiyomi.extension.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ManyuExtensionSourceLoaderTest {
    @Test
    fun `a constructor ignoring interruption cannot block a healthy package or replacement`() = runBlocking {
        val loader = ExtensionSourceLoader(timeoutMillis = 1_000, maxWorkers = 2)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stalled = ExtensionSourceLoader.PackageVersion("stalled", 1, isShared = true)
        try {
            val pending = async {
                runCatching {
                    loader.load(scope, stalled) {
                        started.countDown()
                        while (true) {
                            try {
                                check(release.await(10, TimeUnit.SECONDS))
                                break
                            } catch (_: InterruptedException) {
                                // Simulate an extension that ignores cancellation.
                            }
                        }
                        "late"
                    }
                }
            }
            withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
            val healthy = stalled.copy(name = "healthy")
            assertEquals("registered", loader.load(scope, healthy) { "registered" })
            assertTrue(pending.await().exceptionOrNull()?.message.orEmpty().contains("exceeded"))
            assertTrue(
                runCatching { loader.load(scope, stalled) { "duplicate" } }
                    .exceptionOrNull()?.message.orEmpty().contains("still running"),
            )
            assertEquals("updated", loader.load(scope, stalled.copy(versionCode = 2)) { "updated" })
        } finally {
            release.countDown()
            scope.cancel()
        }
    }
}
