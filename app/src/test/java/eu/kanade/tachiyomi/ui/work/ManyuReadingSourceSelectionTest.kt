package eu.kanade.tachiyomi.ui.work

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.time.Instant

class ManyuReadingSourceSelectionTest {
    private val older = Instant.parse("2026-11-01T00:00:00Z")
    private val newer = Instant.parse("2026-11-02T00:00:00Z")

    @Test
    fun `an unavailable progress edition does not probe an unverified replacement`() = runTest {
        val checked = mutableListOf<String>()
        val result = selectReadingSource(listOf("alternate"), { null }, preferred = "saved") {
            checked += it
            it == "alternate"
        }
        result shouldBe ReadingSourceSelection("saved", verified = false)
        checked shouldBe listOf("saved")
    }

    @Test
    fun `recent edition remains preferred when it has pages`() = runTest {
        val probed = mutableListOf<String>()
        val result = selectReadingSource(listOf("other", "older", "recent"), { if (it == "recent") newer else older }) {
            probed += it
            true
        }

        result shouldBe ReadingSourceSelection("recent", verified = true)
        probed shouldBe listOf("recent")
    }

    @Test
    fun `recent edition failure and an empty page list fall through to an available edition`() = runTest {
        val probed = mutableListOf<String>()
        val lastReads = mapOf("recent" to newer)
        val result = selectReadingSource(listOf("empty", "available", "recent"), lastReads::get) {
            probed += it
            when (it) {
                "recent" -> error("Source unavailable")
                "empty" -> false
                else -> true
            }
        }

        result shouldBe ReadingSourceSelection("available", verified = true)
        probed shouldBe listOf("recent", "empty", "available")
    }

    @Test
    fun `slow edition does not prevent checking the next source`() = runTest {
        val result = selectReadingSource(listOf("slow", "available"), { null }) {
            if (it == "slow") delay(5_000L)
            true
        }

        result shouldBe ReadingSourceSelection("available", verified = true)
    }

    @Test
    fun `all sources failing preserves the recent edition as unverified`() = runTest {
        val lastReads = mapOf("recent" to newer, "older" to older)
        val result = selectReadingSource(listOf("older", "recent"), lastReads::get) { false }

        result shouldBe ReadingSourceSelection("recent", verified = false)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `combined timeout caps the wait across slow sources`() = runTest {
        val result = selectReadingSource(listOf("first", "second", "third", "fourth"), { null }) {
            delay(5_000L)
            true
        }

        result shouldBe ReadingSourceSelection("first", verified = false)
        testScheduler.currentTime shouldBe 12_000L
    }

    @Test
    fun `navigation cancellation stops before any fallback probe`() = runTest {
        val probed = mutableListOf<String>()
        val cancellation = CancellationException("Screen closed")
        val thrown = try {
            selectReadingSource(listOf("first", "second"), { null }) {
                probed += it
                throw cancellation
            }
            null
        } catch (e: CancellationException) {
            e
        }

        thrown shouldBe cancellation
        probed shouldBe listOf("first")
    }
}
