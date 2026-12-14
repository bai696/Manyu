package eu.kanade.tachiyomi.ui.work

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class ManyuWorkOpeningBackendTest {
    private val first = variant(1)
    private val saved = variant(2)
    private val source = mockk<HttpSource> { every { id } returns first.sourceId }
    private val current = AtomicReference<Source?>(source)
    private val registry = mockk<SourceManager> {
        coEvery { get(first.sourceId) } answers { current.get() }
        coEvery { get(saved.sourceId) } returns null
    }
    private val history = mockk<GetHistory> { coEvery { await(any()) } returns emptyList() }
    private val chapters = mockk<ChapterRepository> {
        coEvery { getChapterByMangaId(any(), any()) } returns emptyList()
    }
    private val downloads = mockk<DownloadManager> {
        coEvery { isChapterDownloadedOnDisk(any(), any(), any(), any(), any()) } returns false
    }
    private var disabled = emptySet<String>()
    private val preferences = mockk<SourcePreferences> {
        every { disabledSources } returns mockk<Preference<Set<String>>> {
            every { get() } answers { disabled }
        }
    }
    private val opening = SChapter.create().apply {
        url = "/first/1"
        name = "Chapter 1"
        chapter_number = 1f
    }

    @Test
    fun `remote chapter lookup and page probe share one deadline`() = runBlocking {
        val cancelled = CompletableDeferred<Unit>()
        coEvery { source.getMangaUpdate(any(), any(), false, true) } coAnswers {
            delay(2_000L)
            SMangaUpdate(firstArg(), listOf(opening))
        }
        coEvery { source.getPageList(opening) } coAnswers {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }

        val result = withTimeout(5_500L) { selector(this@runBlocking).select(ManyuWork(listOf(first))) }
        assertEquals(ReadingSourceSelection(first, verified = false), result)
        withTimeout(1_000L) { cancelled.await() }
        coVerify(exactly = 1) { source.getPageList(opening) }
    }

    @Test
    fun `caller cancellation cancels remote chapter lookup`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        coEvery { source.getMangaUpdate(any(), any(), false, true) } coAnswers {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val backend = selector(this)
        val selection = async { backend.select(ManyuWork(listOf(first))) }

        withTimeout(3_000L) { entered.await() }
        selection.cancelAndJoin()
        withTimeout(1_000L) { cancelled.await() }
        coVerify(exactly = 0) { source.getPageList(any()) }
    }

    @Test
    fun `saved progress survives missing registry readiness and tentative grouping`() = runBlocking {
        coEvery { registry.get(saved.sourceId) } coAnswers { awaitCancellation() }
        coEvery { chapters.getChapterByMangaId(saved.manga.id, false) } returns listOf(Chapter.create().copy(lastPageRead = 4))
        val backend = selector(this)
        val variants = listOf(first, saved)

        assertEquals(
            ReadingSourceSelection(saved, verified = false),
            backend.select(ManyuWork(variants, possibleMatch = true)),
        )
        assertEquals(
            ReadingSourceSelection(saved, verified = false),
            withTimeout(5_500L) { backend.select(ManyuWork(variants)) },
        )
        coVerify(exactly = 0) { registry.get(first.sourceId) }
    }

    @Test
    fun `an unreadable stored edition does not select the representative work`() = runBlocking {
        coEvery { chapters.getChapterByMangaId(saved.manga.id, false) } throws IllegalStateException("Read failed")
        val result = selector(this).select(ManyuWork(listOf(first, saved)))
        assertNull(result)
        coVerify(exactly = 0) { registry.get(any()) }
    }

    @Test
    fun `positive page result is rejected after source replacement or disabling`() = runBlocking {
        coEvery { source.getMangaUpdate(any(), any(), false, true) } answers {
            SMangaUpdate(firstArg(), listOf(opening))
        }
        val backend = selector(this)
        val work = ManyuWork(listOf(first))

        val page = Page(0, url = "https://example.test/page-descriptor")
        coEvery { source.getPageList(opening) } returns listOf(page)
        val imageUrl = "https://example.test/page"
        coEvery { source.getImageUrl(page) } returns imageUrl
        coEvery { source.getImage(page, 0L) } answers { imageResponse("<html>Unavailable</html>") }
        val key = ReadingChapterKey(ReadingWorkKey(first.sourceId, first.manga.url), opening.url)
        mockkObject(ImageUtil)
        try {
            every { ImageUtil.findImageType(any<() -> InputStream>()) } answers {
                firstArg<() -> InputStream>().invoke().use {
                    if (it.read() == 0xff) ImageUtil.ImageType.JPEG else null
                }
            }
            assertEquals(ReadingSourceSelection(first, verified = false), backend.select(work))
            coVerify(exactly = 1) { source.getImageUrl(page) }
            assertEquals(imageUrl, page.imageUrl)
            coEvery { source.getImage(page, 0L) } answers { imageResponse("\u00ff\u00d8\u00ff") }
            assertEquals(ReadingSourceSelection(first, verified = true, opening = key), backend.select(work))

            val replacement = mockk<Source> { every { id } returns first.sourceId }
            coEvery { source.getImage(page, 0L) } answers {
                current.set(replacement)
                imageResponse("\u00ff\u00d8\u00ff")
            }
            assertEquals(ReadingSourceSelection(first, verified = false), backend.select(work))

            current.set(source)
            coEvery { source.getImage(page, 0L) } answers {
                disabled = setOf(first.sourceId.toString())
                imageResponse("\u00ff\u00d8\u00ff")
            }
            assertEquals(ReadingSourceSelection(first, verified = false), backend.select(work))
        } finally {
            unmockkObject(ImageUtil)
        }
    }

    @Test
    fun `opening identity resolves only one chapter of the selected edition`() {
        val key = ReadingChapterKey(ReadingWorkKey(first.sourceId, first.manga.url), opening.url)
        val exact = Chapter.create().copy(id = 1, mangaId = first.manga.id, url = opening.url)
        val renamed = exact.copy(name = "Renamed chapter")
        val other = exact.copy(mangaId = saved.manga.id)
        assertEquals(renamed, key.resolve(first.manga, listOf(other, renamed)))
        assertNull(key.resolve(first.manga, listOf(exact, exact.copy(id = 2))))
        assertNull(key.resolve(first.manga.copy(url = "/other-edition"), listOf(exact)))
        assertNull(key.resolve(first.manga, listOf(other)))
    }

    @Test
    fun `wrong remote work or ambiguous chapter cannot be probed`() = runBlocking {
        val backend = selector(this)
        val work = ManyuWork(listOf(first, saved))
        coEvery { source.getMangaUpdate(any(), any(), false, true) } answers {
            SMangaUpdate(firstArg<SManga>().apply { url = "/other-edition" }, listOf(opening))
        }
        assertEquals(ReadingSourceSelection(first, verified = false), backend.select(work))

        coEvery { source.getMangaUpdate(any(), any(), false, true) } answers {
            SMangaUpdate(firstArg(), listOf(opening, opening))
        }
        assertEquals(ReadingSourceSelection(first, verified = false), backend.select(work))
        coVerify(exactly = 0) { source.getPageList(any()) }
        coVerify(exactly = 0) { registry.get(saved.sourceId) }
    }

    @Test
    fun `a blocking extension does not keep the caller waiting or release its slot early`() = runBlocking {
        val slots = Semaphore(1)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val timedOut = async {
                withTimeoutOrNull(1_000L) {
                    runWorkOpeningProbe(this@runBlocking, slots) {
                        entered.complete(Unit)
                        release.await()
                        true
                    }
                }
            }

            withTimeout(900L) { entered.await() }
            assertNull(withTimeout(2_000L) { timedOut.await() })
            assertEquals(0, slots.availablePermits)
            assertNull(runWorkOpeningProbe(this, slots) { error("Slot should be held") })
        } finally {
            release.countDown()
        }
        withTimeout(2_000L) {
            while (slots.availablePermits == 0) yield()
        }
        assertEquals(true, runWorkOpeningProbe(this, slots) { true })
    }

    @Test
    fun `fresh confirmed work falls back only to an unambiguous readable start`() = runBlocking {
        val alternate = mockk<HttpSource> { every { id } returns saved.sourceId }
        coEvery { registry.get(saved.sourceId) } returns alternate
        val next = SChapter.create().apply {
            url = "/second/1"
            name = "Chapter 1"
            chapter_number = 1f
        }
        val work = ManyuWork(listOf(first, saved).map { it.copy(manga = it.manga.copy(author = "Writer")) })
        coEvery { source.getMangaUpdate(any(), any(), false, true) } answers { SMangaUpdate(firstArg(), listOf(opening)) }
        coEvery { alternate.getMangaUpdate(any(), any(), false, true) } answers { SMangaUpdate(firstArg(), listOf(next)) }
        val banner = Page(0, imageUrl = "https://example.test/banner")
        val body = Page(1, imageUrl = "https://example.test/body")
        coEvery { source.getPageList(opening) } returns listOf(banner, body)
        coEvery { source.getImage(banner, 0L) } answers { imageResponse("image") }
        coEvery { source.getImage(body, 0L) } throws java.io.IOException("body unavailable")
        val page = Page(0, imageUrl = "https://example.test/chapter")
        coEvery { alternate.getPageList(next) } returns listOf(page)
        coEvery { alternate.getImage(page, 0L) } answers { imageResponse("image") }
        mockkObject(ImageUtil)
        try {
            every { ImageUtil.findImageType(any<() -> InputStream>()) } returns ImageUtil.ImageType.JPEG
            val result = selector(this).select(work)
            assertEquals(true, result?.verified)
            assertEquals(saved.sourceId, result?.candidate?.sourceId)
            assertEquals(next.url, result?.opening?.chapterUrl)
            coVerify(exactly = 1) { source.getImage(body, 0L) }
            coVerify(exactly = 1) { source.getPageList(opening) }
        } finally {
            unmockkObject(ImageUtil)
        }
    }

    @Test
    fun freshWorkPrefersReadableChineseAndRetainsEnglishFallback() = runBlocking {
        val alternate = mockk<HttpSource> { every { id } returns saved.sourceId }
        coEvery { registry.get(saved.sourceId) } returns alternate
        val englishChapters = (1..4).map { n ->
            SChapter.create().apply {
                url = "/english/$n"
                name = "Chapter $n"
                chapter_number = n.toFloat()
            }
        }
        val work = ManyuWork(listOf(saved.copy(language = "en"), first).map {
            it.copy(manga = it.manga.copy(author = "Writer"))
        })
        coEvery { source.getMangaUpdate(any(), any(), false, true) } answers { SMangaUpdate(firstArg(), listOf(opening)) }
        coEvery { alternate.getMangaUpdate(any(), any(), false, true) } answers { SMangaUpdate(firstArg(), englishChapters) }
        coEvery { downloads.isChapterDownloadedOnDisk(any(), any(), any(), any(), any()) } returns true
        val counts = mapOf(saved.chapterCountKey to 4)
        assertEquals(first.sourceId, selector(this).select(work, counts)?.candidate?.sourceId)
        disabled = setOf(first.sourceId.toString())
        assertEquals(saved.sourceId, selector(this).select(work, counts)?.candidate?.sourceId)
    }

    private fun selector(scope: CoroutineScope) =
        SelectManyuSource(scope, registry, history, chapters, downloads, preferences)

    private fun imageResponse(body: String): Response = Response.Builder()
        .request(Request.Builder().url("https://example.test/page").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toByteArray(Charsets.ISO_8859_1).toResponseBody("image/jpeg".toMediaType()))
        .build()

    private fun variant(id: Long): WorkVariant {
        val manga = Manga.create().copy(id = id, source = id, url = "/edition/$id", title = "A Work")
        return WorkVariant(id, "Source $id", "zh", manga)
    }
}
