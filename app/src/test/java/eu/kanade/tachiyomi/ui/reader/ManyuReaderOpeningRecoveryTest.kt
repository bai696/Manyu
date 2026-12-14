package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.chapter.model.Chapter
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.time.Duration.Companion.milliseconds

class ManyuReaderOpeningRecoveryTest {
    @Test
    fun `refreshes the exact chapter and loads its resume page after a cached URL fails`() {
        val chapter = ReaderChapter(Chapter.create().copy(id = 23, mangaId = 12, url = "/exact", lastPageRead = 1))
        val cache = mockk<ChapterCache> {
            every { getPageListFromCache(chapter.chapter) } returns listOf(
                Page(0, imageUrl = "unused"),
                Page(1, imageUrl = "stale"),
            )
            every { isImageInCache("stale") } returns false
            every { getImageFile("fresh") } returns File("fixture-only")
            every { putImageToCache("fresh", any()) } returns Unit
        }
        val source = mockk<HttpSource> {
            coEvery { getPageList(match { it.url == "/exact" }) } returns listOf(
                Page(0, imageUrl = "unused"),
                Page(1, imageUrl = "fresh"),
            )
            coEvery { getImage(match { it.index == 1 && it.imageUrl == "stale" }, 0) } throws
                IOException("Expired image URL")
            coEvery { getImage(match { it.index == 1 && it.imageUrl == "fresh" }, 0) } returns Response.Builder()
                .request(Request.Builder().url("https://example.invalid/fresh").build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(byteArrayOf().toResponseBody())
                .build()
        }
        mockkObject(ImageUtil)
        try {
            every { ImageUtil.findImageType(any<() -> InputStream>()) } returns ImageUtil.ImageType.JPEG
            val pages = runBlocking {
                supervisorScope {
                    val loader = HttpPageLoader(chapter, source, cache, this) { true }
                    try {
                        recoverReaderOpening { refresh -> loader.getOpeningPages(chapter.chapter.lastPageRead, refresh) }
                    } finally {
                        loader.recycle()
                    }
                }
            }
            assertEquals(Page.State.Queue, pages[0].status)
            assertEquals(Page.State.Ready, pages[1].status)
            assertEquals("fresh", pages[1].imageUrl)
            assertEquals(1, chapter.chapter.lastPageRead)
            coVerify(exactly = 1) { source.getPageList(match { it.url == "/exact" }) }
            coVerify(exactly = 2) { source.getImage(match { it.index == 1 }, 0) }
        } finally {
            unmockkObject(ImageUtil)
        }
    }

    @Test
    fun `recovers once with refreshed pages and stops after a second failure`() {
        val attempts = mutableListOf<Boolean>()
        val chapterId = 23L
        val opened = runBlocking {
            recoverReaderOpening { refresh ->
                attempts += refresh
                if (!refresh) throw IOException("Initial page load failed")
                chapterId
            }
        }
        assertEquals(chapterId, opened)
        assertEquals(listOf(false, true), attempts)

        attempts.clear()
        val failure = assertThrows(IOException::class.java) {
            runBlocking {
                recoverReaderOpening<Unit> { refresh ->
                    attempts += refresh
                    throw IOException(if (refresh) "Retry failed" else "Initial load failed")
                }
            }
        }
        assertEquals("Retry failed", failure.message)
        assertEquals(listOf(false, true), attempts)
    }

    @Test
    fun `deadline and navigation cancellation do not launch another attempt`() {
        val attempts = mutableListOf<Boolean>()
        val failure = assertThrows(IOException::class.java) {
            runBlocking {
                recoverReaderOpening<Unit>(250.milliseconds) { refresh ->
                    attempts += refresh
                    awaitCancellation()
                }
            }
        }
        assertEquals("Opening chapter timed out", failure.message)
        assertEquals(listOf(false), attempts)

        attempts.clear()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                recoverReaderOpening<Unit> { refresh ->
                    attempts += refresh
                    throw CancellationException("Reader closed")
                }
            }
        }
        assertEquals(listOf(false), attempts)
    }
}
