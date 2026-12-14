package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.ui.work.ReadingChapterKey
import eu.kanade.tachiyomi.ui.work.ReadingWorkKey
import eu.kanade.tachiyomi.ui.work.ReviewedOpening
import eu.kanade.tachiyomi.ui.work.reviewedReaderAlternate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class ManyuReviewedReaderAlternateTest {
    private val original = ReadingChapterKey(ReadingWorkKey(1, "/original"), "/chapter-one")
    private val alternate = ReadingChapterKey(ReadingWorkKey(2, "/alternate"), "/matching-chapter")
    private val fixture = ReviewedOpening(original, alternate)

    @Test
    fun requiresAnExactDirectedPair() {
        assertNull(reviewedReaderAlternate(original))
        assertEquals(alternate, reviewedReaderAlternate(original, setOf(fixture)))
        assertNull(reviewedReaderAlternate(alternate, setOf(fixture)))
        assertNull(reviewedReaderAlternate(original.copy(chapterUrl = "/chapter-two"), setOf(fixture)))
        val otherWork = original.copy(work = original.work.copy(mangaUrl = "/other-work"))
        assertNull(reviewedReaderAlternate(otherWork, setOf(fixture)))
        val sameSource = alternate.copy(work = alternate.work.copy(sourceId = original.work.sourceId))
        assertNull(reviewedReaderAlternate(original, setOf(ReviewedOpening(original, sameSource))))
        val second = ReviewedOpening(original, alternate.copy(chapterUrl = "/another-chapter"))
        assertNull(reviewedReaderAlternate(original, setOf(fixture, second)))
    }

    @Test
    fun resolvesOnlyTheAlternatesOwnUniqueStoredChapter() {
        val key = requireNotNull(reviewedReaderAlternate(original, setOf(fixture)))
        val manga = Manga.create().copy(id = 200, source = alternate.work.sourceId, url = alternate.work.mangaUrl)
        val chapter = Chapter.create().copy(id = 201, mangaId = manga.id, url = alternate.chapterUrl, lastPageRead = 2)
        val originalRow = chapter.copy(id = 101, mangaId = 100, lastPageRead = 9)
        assertEquals(chapter, key.resolve(manga, listOf(originalRow, chapter)))
        assertNull(key.resolve(manga, listOf(originalRow)))
        assertNull(key.resolve(manga, listOf(chapter, chapter.copy(id = 202))))
    }
}
