package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ManyuReaderQueueTest {
    @Test
    fun `new chapter starts without waiting for an unrelated cancelled prefetch`() = runTest {
        val current = MutableStateFlow<String?>("chapter-a/0")
        val trace = mutableListOf<String>()
        val queue = ManyuReaderQueue<String, String>(
            key = { it },
            foreground = { page, _ ->
                trace += "foreground $page"
                true
            },
            prefetch = { page, setPage ->
                setPage("$page/next")
                try {
                    delay(60_000)
                    trace += "stale $page"
                } finally {
                    trace += "stopped $page"
                }
            },
        )
        backgroundScope.launch { queue.run(current) }
        runCurrent()
        current.value = "chapter-b/0"
        runCurrent()
        assertEquals(listOf("foreground chapter-a/0", "stopped chapter-a/0", "foreground chapter-b/0"), trace)
        assertEquals(0L, testScheduler.currentTime)
        current.value = null
        runCurrent()
        assertEquals("stopped chapter-b/0", trace.last())
        assertFalse(trace.any { it.startsWith("stale") })
    }

    @Test
    fun `promotion joins the in flight request for the same page`() = runTest {
        val current = MutableStateFlow<String?>("1/0")
        val flights = ManyuPageFlights<String, Int>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        var shown: Int? = null
        var keptPrefetch = false
        val queue = ManyuReaderQueue<String, String>(
            key = { it },
            foreground = { page, promoted ->
                if (page == "1/1") {
                    keptPrefetch = promoted
                    shown = flights.run(page) { ++calls }
                }
                true
            },
            prefetch = { page, setPage ->
                if (page == "1/0") {
                    setPage("1/1")
                    flights.run("1/1") {
                        calls++
                        release.await()
                        42
                    }
                }
            },
        )
        backgroundScope.launch { queue.run(current) }
        runCurrent()
        current.value = "1/1"
        runCurrent()
        assertTrue(keptPrefetch)
        assertEquals(1, calls)
        assertEquals(null, shown)
        release.complete(Unit)
        runCurrent()
        assertEquals(42, shown)
        assertEquals(1, calls)
    }

    @Test
    fun `failed pages are eligible again after leaving and revisiting`() = runTest {
        val current = MutableStateFlow<String?>("1/2")
        var attempts = 0
        var prefetches = 0
        val queue = ManyuReaderQueue<String, String>(
            key = { it },
            foreground = { page, _ -> page == "1/2" && ++attempts == 2 },
            prefetch = { _, _ -> prefetches++ },
        )
        backgroundScope.launch { queue.run(current) }
        runCurrent()
        assertEquals(0, prefetches)
        current.value = null
        runCurrent()
        current.value = "1/2"
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, prefetches)
    }

    @Test
    fun `a surviving in flight waiter can take over a cancelled owner`() = runTest {
        val flights = ManyuPageFlights<String, String>()
        val result = CompletableDeferred<String>()
        val owner = launch { flights.run("page") { awaitCancellation() } }
        runCurrent()
        launch { result.complete(flights.run("page") { "retry" }) }
        advanceTimeBy(100)
        assertFalse(result.isCompleted)
        owner.cancel()
        runCurrent()
        assertEquals("retry", result.await())
    }
}
