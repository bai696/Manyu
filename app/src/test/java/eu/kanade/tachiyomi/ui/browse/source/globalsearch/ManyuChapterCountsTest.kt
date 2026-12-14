package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.ui.work.ManyuWork
import eu.kanade.tachiyomi.ui.work.WorkVariant
import eu.kanade.tachiyomi.ui.work.chapterCountKey
import eu.kanade.tachiyomi.ui.work.chapterCountVariant
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga

class ManyuChapterCountsTest {

    @Test
    fun `duplicate scanlator uploads count once`() {
        val chapters = listOf(
            chapter("第1话"),
            chapter("第1话"),
            chapter(" 第2话 "),
            chapter("第3话"),
            chapter(""),
        )
        distinctChapterCount(chapters) shouldBe 3
    }

    @Test
    fun `unnamed chapters fall back to the raw size`() {
        distinctChapterCount(listOf(chapter(""), chapter("  "))) shouldBe 2
        distinctChapterCount(emptyList()) shouldBe 0
    }

    @Test
    fun `more chapters wins inside a relevance group and never crosses groups`() {
        val teaser = work(1, "Blue Sea")
        val full = work(2, "Blue Sea")
        val unknown = work(3, "Blue Sea")
        val related = work(4, "Blue Sea Stories")

        val works = listOf(
            SearchWork(teaser, relevance = 0),
            SearchWork(unknown, relevance = 0),
            SearchWork(related, relevance = 3),
            SearchWork(full, relevance = 0),
        )
        val counts = mapOf(
            teaser.chapterCountVariant().chapterCountKey to 5,
            full.chapterCountVariant().chapterCountKey to 200,
            related.chapterCountVariant().chapterCountKey to 999,
        )

        orderWorksByChapters(works, counts).map { it.work.representative.manga.id } shouldBe
            listOf(2L, 1L, 3L, 4L)
    }

    @Test
    fun `equal counts keep the textual order`() {
        val first = work(1, "Blue Sea")
        val second = work(2, "Blue Sea")
        val works = listOf(SearchWork(first, 0), SearchWork(second, 0))
        val counts = mapOf(first.chapterCountVariant().chapterCountKey to 10, second.chapterCountVariant().chapterCountKey to 10)

        orderWorksByChapters(works, counts).map { it.work.representative.manga.id } shouldBe listOf(1L, 2L)
        orderWorksByChapters(works, emptyMap()) shouldBe works
    }

    private fun chapter(name: String): SChapter = SChapter.create().also { it.name = name }

    private fun work(sourceId: Long, title: String): ManyuWork {
        val manga = Manga.create().copy(id = sourceId, title = title, source = sourceId, url = "/$sourceId")
        return ManyuWork(listOf(WorkVariant(sourceId, "Source $sourceId", "zh", manga)))
    }
}
