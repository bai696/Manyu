package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.home.CatalogueFeed
import eu.kanade.tachiyomi.ui.home.CataloguePage
import eu.kanade.tachiyomi.ui.home.ManyuCategory
import eu.kanade.tachiyomi.ui.home.recommendationSections
import eu.kanade.tachiyomi.ui.work.alternateWorkQuery
import eu.kanade.tachiyomi.ui.work.titleKey
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.Source as DomainSource

class ManyuSearchRankingTest {

    @Test
    fun `exact prefix substring and unmatched titles sort in relevance order`() {
        val hits = listOf(
            hit(1, "A Story"),
            hit(2, "The Blue Sea"),
            hit(3, "BLUE SEA", sourceId = 4),
            hit(4, "Blue Sea Stories"),
            hit(5, "Sea and Blue"),
            hit(6, "Blue Sea", sourceId = 1),
        )

        val expected = listOf(6L, 3L, 4L, 2L, 5L, 1L)
        rankSearchHits(" blue   sea ", hits).flatten().map { it.manga.id } shouldBe expected
        rankSearchHits(" blue   sea ", hits.reversed()).flatten().map { it.manga.id } shouldBe expected
    }

    @Test
    fun `matching title author and language retain all source editions`() {
        val first = hit(1, "Café", author = "A. Writer", artist = "Artist")
        val second = hit(2, "Cafe\u0301", sourceId = 2, author = "a. writer", artist = "artist")
        val group = rankSearchHits("café", listOf(second, first, first)).single()
        group.map { it.source.id to it.manga.url } shouldBe listOf(1L to "/1", 2L to "/2")
    }

    @Test
    fun `weak titles contradictory credits and ambiguous same source editions stay separate`() {
        val hits = listOf(
            hit(1, "Shared Title"),
            hit(2, "Shared Title", sourceId = 2, author = "Unknown"),
            hit(3, "Shared Title", sourceId = 3, author = "A", artist = "X"),
            hit(4, "Shared Title", sourceId = 4, author = "A", artist = "Y"),
            hit(5, "Shared Title", sourceId = 5, author = "B"),
            hit(6, "Shared Title", sourceId = 6, author = "B", language = "ja"),
            hit(7, "Shared Title!", sourceId = 7, author = "B"),
            hit(8, "Ambiguous", author = "C"),
            hit(9, "Ambiguous", author = "C"),
            hit(10, "Ambiguous", sourceId = 2, author = "C"),
        )
        // Same title with contradictory authors stays apart; one author cluster may merge its editions.
        rankSearchHits("shared title", hits).map { it.size }.sorted() shouldBe listOf(1, 1, 1, 1, 1, 1, 1, 3)
    }

    @Test
    fun traditionalChineseAndAliasesRankFirst() {
        val hits = listOf(
            hit(1, "葬送的芙莉蓮", sourceId = 1, language = "zh"),
            hit(2, "Ｆｒｉｅｒｅｎ！", sourceId = 2, language = "zh"),
            hit(3, "葬送的芙莉莲 外传", sourceId = 3, language = "zh"),
            hit(4, "Frieren", sourceId = 4, language = "en"),
        )
        val ranked = rankSearchWorks("葬送的芙莉莲", hits.map { it.asVariant() })
        // Every alias spelling of the same work now shares one card, across scripts and languages.
        ranked.map { it.relevance } shouldBe listOf(0, 1)
        val candidate = ranked.first().work
        candidate.possibleMatch shouldBe true
        candidate.variants.map { it.manga.id }.toSet() shouldBe setOf(1L, 2L, 4L)
        titleKey("鋼之煉金術師") shouldBe titleKey("钢之炼金术师")
        alternateWorkQuery("Naruto", "zh") shouldBe "火影忍者"
        alternateWorkQuery("火与路", "en") shouldBe null
    }

    @Test
    fun sideStoriesSequelsRemakesAndLanguagesStaySeparate() {
        val hits = listOf(
            hit(1, "Naruto", author = "A"),
            hit(2, "Naruto: Side Story", sourceId = 2, author = "A"),
            hit(3, "Naruto 2", sourceId = 3, author = "A"),
            hit(4, "Naruto Remake", sourceId = 4, author = "A"),
            hit(5, "火影忍者", sourceId = 5, author = "A", language = "zh"),
            hit(6, "火与路", sourceId = 6, author = "A"),
        )
        // Aliased main editions share a card; every derivative title stays on its own.
        rankSearchHits("Naruto", hits).map { it.size }.sorted() shouldBe listOf(1, 1, 1, 1, 2)
        (titleKey("火与路") == titleKey("火影忍者")) shouldBe false
    }

    @Test
    fun exactCandidatesAndDuplicateUrlsRetainSourceScope() {
        val first = hit(1, "海, 风", language = "zh").let { it.copy(manga = it.manga.copy(author = "同一作者")) }
        val second = hit(2, "海風", sourceId = 2, language = "zh").let { it.copy(manga = it.manga.copy(author = "同一作者")) }
        val sharedUrl = second.copy(manga = second.manga.copy(url = first.manga.url))
        val hits = listOf(first, first, sharedUrl)
        val work = rankSearchWorks("海风", hits.map { it.asVariant() }).single().work
        work.possibleMatch shouldBe false
        work.variants.map { it.sourceId to it.manga.id } shouldBe listOf(1L to 1L, 2L to 2L)

        val sameSourceEdition = first.copy(manga = first.manga.copy(id = 3, url = "/edition"))
        rankSearchHits("海风", hits + sameSourceEdition).map { it.size } shouldBe listOf(1, 1, 1)
    }

    @Test
    fun japaneseAndCompletedSectionsRequireEvidence() {
        val source = DomainSource(1L, "zh", "Test", supportsLatest = true, isStub = false)
        val known = hit(1, "電鋸人", language = "zh").manga
        val unknown = hit(2, "火与路", language = "zh").manga.copy(status = SManga.COMPLETED.toLong())
        val completed = hit(3, "Another Work", language = "zh").manga.copy(
            initialized = true,
            status = SManga.COMPLETED.toLong(),
        )
        val sections = recommendationSections(
            listOf(
                CataloguePage(source, CatalogueFeed.Popular, listOf(unknown, known)),
                CataloguePage(source, CatalogueFeed.Latest, listOf(completed, unknown)),
            ),
        ).associate { section -> section.title to section.works.map { it.representative.manga.id } }
        sections["今日精选"] shouldBe listOf(2L)
        sections["热门日漫"] shouldBe listOf(1L)
        sections["近期更新"] shouldBe listOf(3L, 2L)
        sections["完结佳作"] shouldBe listOf(3L)
    }

    @Test
    fun categoriesUseExplicitTagsAndRejectConflictingStatuses() {
        val chinese = hit(1, "海风", sourceId = 1, author = "作者", language = "zh").asVariant()
        val korean = hit(2, "海風", sourceId = 2, author = "作者", language = "ko").asVariant()
        val untagged = eu.kanade.tachiyomi.ui.work.ManyuWork(listOf(chinese, korean))
        ManyuCategory.Chinese.matches(untagged) shouldBe false
        ManyuCategory.Korean.matches(untagged) shouldBe false

        val tagged = untagged.copy(
            variants = listOf(
                chinese.copy(manga = chinese.manga.copy(genre = listOf("冒險", "Manhwa"), status = SManga.COMPLETED.toLong())),
                korean.copy(manga = korean.manga.copy(status = SManga.ONGOING.toLong())),
            ),
        )
        ManyuCategory.Adventure.matches(tagged) shouldBe true
        ManyuCategory.Korean.matches(tagged) shouldBe true
        ManyuCategory.Completed.matches(tagged) shouldBe false
        ManyuCategory.Ongoing.matches(tagged) shouldBe false
    }

    @Test
    fun aliasSideStoriesRemainRelatedWithoutIdentityMerge() {
        for ((query, title) in listOf("Naruto" to "火影忍者 外传", "火影忍者" to "Naruto: Side Story")) {
            val ranked = rankSearchWorks(query, listOf(hit(1, title), hit(2, query, sourceId = 2)).map { it.asVariant() })
            ranked.map { it.relevance } shouldBe listOf(0, 1)
            ranked.map { it.work.variants.size } shouldBe listOf(1, 1)
        }
    }

    private fun hit(
        id: Long,
        title: String,
        sourceId: Long = 1,
        author: String? = null,
        artist: String? = null,
        language: String = "en",
    ): ManyuSearchHit {
        val source = mockk<Source>()
        every { source.id } returns sourceId
        every { source.lang } returns language
        every { source.name } returns "Source $sourceId"
        val manga = Manga.create().copy(id = id, title = title, source = sourceId, url = "/$id", author = author, artist = artist)
        return ManyuSearchHit(source, manga)
    }

    @Test
    fun `latin terms only match whole words`() {
        val hits = listOf(
            hit(1, "Batman"),
            hit(2, "Woman"),
            hit(3, "Man of Steel"),
            hit(4, "Manager"),
        )
        val ranked = rankSearchWorks("man", hits.map { it.asVariant() })
        val byId = ranked.flatMap { work -> work.work.variants.map { it.manga.id to work.relevance } }.toMap()
        byId[3L] shouldBe 1
        byId[1L] shouldBe 4
        byId[2L] shouldBe 4
        byId[4L] shouldBe 4
    }

    @Test
    fun `accents and kana fold for matching`() {
        val accented = listOf(hit(1, "Pokémon"))
        rankSearchWorks("pokemon", accented.map { it.asVariant() }).single().relevance shouldBe 0
        val kana = listOf(hit(1, "ナルト"))
        rankSearchWorks("なると", kana.map { it.asVariant() }).single().relevance shouldBe 0
    }

    @Test
    fun `empty error and loading transitions preserve ranked input identity`() {
        val s1 = mockk<Source>().apply {
            every { id } returns 1L
            every { lang } returns "zh"
            every { name } returns "S1"
        }
        val s2 = mockk<Source>().apply {
            every { id } returns 2L
            every { lang } returns "zh"
            every { name } returns "S2"
        }
        val s3 = mockk<Source>().apply {
            every { id } returns 3L
            every { lang } returns "all"
            every { name } returns "S3"
        }
        val m1 = Manga.create().copy(id = 1L, title = "一人之下", source = 1L, url = "/1")
        val m2 = Manga.create().copy(id = 2L, title = "一人之下", source = 3L, url = "/2")
        val hit1 = SearchItemResult.Success(listOf(m1))

        val initial = mapOf(s1 to hit1, s2 to SearchItemResult.Loading)
        val afterEmptyAndLoading = mapOf(
            s1 to hit1,
            s2 to SearchItemResult.Success(emptyList()),
            s3 to SearchItemResult.Loading,
        )
        val afterError = mapOf(
            s1 to hit1,
            s2 to SearchItemResult.Error(IllegalStateException("fail")),
            s3 to SearchItemResult.Loading,
        )
        val afterNewHit = mapOf(
            s1 to hit1,
            s2 to SearchItemResult.Success(emptyList()),
            s3 to SearchItemResult.Success(listOf(m2)),
        )

        hasSameRankedInput(initial, afterEmptyAndLoading) shouldBe true
        hasSameRankedInput(initial, afterError) shouldBe true
        hasSameRankedInput(initial, afterNewHit) shouldBe false
        hasSameRankedInput(afterNewHit, initial) shouldBe false
    }
}
