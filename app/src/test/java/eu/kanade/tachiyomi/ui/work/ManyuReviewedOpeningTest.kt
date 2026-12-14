package eu.kanade.tachiyomi.ui.work

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ManyuReviewedOpeningTest {
    @Test
    fun `requires both reviewed edition URLs and both chapter URLs`() {
        val original = ReadingChapterKey(ReadingWorkKey(1, "/a"), "/one")
        val alternate = ReadingChapterKey(ReadingWorkKey(2, "/b"), "/chapter-one")
        val reviewed = setOf(ReviewedOpening(original, alternate))
        assertTrue(isReviewedOpening(original, alternate, reviewed))
        assertFalse(isReviewedOpening(null, alternate, reviewed))
        assertFalse(isReviewedOpening(original, alternate.copy(chapterUrl = "/chapter-two"), reviewed))
        assertFalse(isReviewedOpening(original, alternate.copy(work = alternate.work.copy(mangaUrl = "/c")), reviewed))
        assertFalse(isReviewedOpening(alternate, original, reviewed))
        assertFalse(isReviewedOpening(original, alternate, emptySet()))
    }
}
