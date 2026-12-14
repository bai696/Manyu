package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.manga.ChapterList
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.history.model.History
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

class ManyuReadingChapterTest {
    private val prologue = Chapter.create().copy(id = 1L, chapterNumber = 9.0, sourceOrder = 2L)
    private val chapterOne = Chapter.create().copy(id = 2L, chapterNumber = 1.0, sourceOrder = 1L)
    private val chapterTwo = Chapter.create().copy(id = 3L, chapterNumber = 2.0, sourceOrder = 0L)

    @Test
    fun `first chapter follows configured order independent of the display direction`() {
        val chapters = listOf(chapterTwo, prologue, chapterOne)
        val sourceOrder = Manga.create()
        val numberOrder = sourceOrder.copy(chapterFlags = Manga.CHAPTER_SORTING_NUMBER or Manga.CHAPTER_SORT_DESC)
        chapters.firstReadingChapter(sourceOrder) shouldBe prologue
        chapters.firstReadingChapter(numberOrder) shouldBe chapterOne

        val forwardOrder = chapters.sortedWith(getChapterSort(sourceOrder, sortDescending = false))
        selectReadingChapter(forwardOrder) shouldBe prologue
        selectReadingChapter(emptyList()) shouldBe null
    }

    @Test
    fun `latest valid history restores the original unfinished chapter and page`() {
        val partial = chapterTwo.copy(lastPageRead = 12)
        val chapters = listOf(prologue, chapterOne, partial)
        val history = listOf(record(99L, 300), record(partial.id, 200), record(chapterOne.id, 100))

        selectReadingChapter(chapters, history = history) shouldBe partial
        selectReadingChapter(chapters, chapterId = partial.id)?.lastPageRead shouldBe 12
        selectReadingChapter(chapters)?.lastPageRead shouldBe 12
    }

    @Test
    fun `completed history advances to the next unread chapter or reopens the last recorded one`() {
        val read = chapterOne.copy(read = true)
        val last = chapterTwo.copy(read = true)
        selectReadingChapter(listOf(prologue, read, chapterTwo), chapterId = read.id) shouldBe chapterTwo
        selectReadingChapter(listOf(prologue, read, last), chapterId = last.id) shouldBe last
    }

    @Test
    fun `first read prefers a numbered main chapter but preserves an explicit prologue`() {
        val intro = prologue.copy(chapterNumber = 0.0)
        val extra = prologue.copy(id = 9L, chapterNumber = 0.5)
        val chapters = listOf(intro, extra, chapterOne)
        selectReadingChapter(chapters) shouldBe chapterOne
        selectReadingChapter(chapters, chapterId = intro.id) shouldBe intro
    }

    @Test
    fun `unavailable recorded chapter does not restart the work`() {
        selectReadingChapter(listOf(chapterOne), history = listOf(record(chapterTwo.id, 100))) shouldBe null
    }

    private fun record(chapterId: Long, timestamp: Long) =
        History.create().copy(id = chapterId, chapterId = chapterId, readAt = Instant.fromEpochMilliseconds(timestamp))

    @Test
    fun `first read skips chapters without a download and honors bookmark eligibility`() {
        val manga = Manga.create().copy(source = 42L, chapterFlags = Manga.CHAPTER_SHOW_BOOKMARKED)
        val eligible = chapterTwo.copy(bookmark = true)
        val items = listOf(
            ChapterList.Item(prologue.copy(bookmark = true), Download.State.NOT_DOWNLOADED),
            ChapterList.Item(chapterOne, Download.State.DOWNLOADED),
            ChapterList.Item(eligible, Download.State.DOWNLOADED),
        )
        items.selectEligibleReadingChapter(manga, emptyList(), TriState.ENABLED_IS) shouldBe eligible
        items.take(2).selectEligibleReadingChapter(manga, emptyList(), TriState.ENABLED_IS) shouldBe null
    }

    @Test
    fun `excluded saved chapter falls back to eligible history with its saved page`() {
        val manga = Manga.create().copy(source = 42L)
        val saved = chapterTwo.copy(lastPageRead = 12)
        val items = listOf(
            ChapterList.Item(prologue, Download.State.DOWNLOADED),
            ChapterList.Item(chapterOne.copy(lastPageRead = 6), Download.State.NOT_DOWNLOADED),
            ChapterList.Item(saved, Download.State.DOWNLOADED),
        )
        val history = listOf(record(chapterOne.id, 200), record(saved.id, 100))
        items.selectEligibleReadingChapter(manga, history, TriState.ENABLED_IS) shouldBe saved
        selectReadingChapter(listOf(prologue, saved), chapterId = chapterOne.id, history = history) shouldBe saved
    }
}
