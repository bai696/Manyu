package eu.kanade.tachiyomi.ui.work

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga

class ManyuWorkIdentityTest {

    @Test
    fun `simplified and traditional editions of one title share a card`() {
        val works = groupWorks(
            listOf(
                variant(1, "咒术回战", language = "zh", author = "芥见下下"),
                variant(2, "咒術迴戰", language = "zh-tw", author = "芥見下々"),
            ),
        )
        works.size shouldBe 1
        works.single().sourceCount shouldBe 2
        works.single().variants.map { it.manga.url } shouldBe listOf("/1", "/2")
    }

    @Test
    fun `known aliases merge across languages but keep every source id and url`() {
        val works = groupWorks(
            listOf(
                variant(1, "咒术回战", language = "zh", author = "芥见下下"),
                variant(2, "Jujutsu Kaisen", language = "en", author = "Gege Akutami"),
                variant(3, "呪術廻戦", language = "ja", author = "芥見下々"),
            ),
        )
        works.size shouldBe 1
        works.single().possibleMatch shouldBe false
        works.single().variants.map { it.sourceId to it.manga.url } shouldBe
            listOf(1L to "/1", 2L to "/2", 3L to "/3")
    }

    @Test
    fun `side stories sequels novels spin-offs and anthologies stay separate from the main title`() {
        val titles = listOf(
            "火影忍者 外传" to "zh",
            "火影忍者 番外篇" to "zh",
            "火影忍者 第二部" to "zh",
            "火影忍者 小说版" to "zh",
            "火影忍者 同人" to "zh",
            "Naruto: Side Story" to "en",
            "Naruto Spin-off" to "en",
            "Naruto Anthology" to "en",
            "Naruto Remake" to "en",
            "ナルト 外伝" to "ja",
        )
        val works = groupWorks(
            listOf(variant(1, "火影忍者", language = "zh", author = "岸本齐史")) +
                titles.mapIndexed { index, (title, lang) ->
                    variant((index + 2).toLong(), title, language = lang, author = "岸本齐史")
                },
        )
        works.size shouldBe titles.size + 1
        works.all { it.sourceCount == 1 } shouldBe true
    }

    @Test
    fun `numeric editions retain their digits and separators after title normalization`() {
        val titles = listOf("Naruto", "Naruto 2", "Naruto ２", "Naruto II", "Naruto 1.2", "Naruto 1-2", "Naruto 12")
        val variants = titles.mapIndexed { index, title -> variant(index.toLong(), title, author = "岸本齐史") }

        groupWorks(variants).map { it.variants.map { edition -> edition.manga.title } } shouldBe listOf(
            listOf("Naruto"),
            listOf("Naruto 2", "Naruto ２"),
            listOf("Naruto II"),
            listOf("Naruto 1.2"),
            listOf("Naruto 1-2"),
            listOf("Naruto 12"),
        )
    }

    @Test
    fun `contradictory authors keep separate cards`() {
        val works = groupWorks(
            listOf(
                variant(1, "同名作品", language = "zh", author = "作者甲"),
                variant(2, "同名作品", language = "zh-tw", author = "作者乙"),
            ),
        )
        works.size shouldBe 2
    }

    @Test
    fun `different scripts substring names and character overlap do not establish author identity`() {
        val authorPairs = listOf(
            "王小明" to "Jane Smith",
            "Alex Lee" to "Alex Lee Jr",
            "Akira Mori" to "Akira Miro",
        )
        for ((firstAuthor, secondAuthor) in authorPairs) {
            val first = variant(1, "Shared Title", author = firstAuthor)
            val second = variant(2, "Shared Title", author = secondAuthor)

            groupWorks(listOf(first, second)).map { it.variants } shouldBe listOf(listOf(first), listOf(second))
        }
    }

    @Test
    fun `missing author on a curated title produces a possible match`() {
        val works = groupWorks(
            listOf(
                variant(1, "葬送的芙莉莲", language = "zh", author = "山田钟人"),
                variant(2, "葬送的芙莉莲", language = "zh-tw", author = null),
            ),
        )
        works.size shouldBe 1
        works.single().possibleMatch shouldBe true
        works.single().sourceCount shouldBe 2
    }

    @Test
    fun `generic same-name titles with missing authors stay separate`() {
        val uncredited = listOf(
            variant(1, "海, 风", author = null),
            variant(2, "海風", author = "Unknown"),
            variant(3, "海风", author = "不詳"),
        )
        val credited = variant(4, "海风", author = "王小明")

        groupWorks(uncredited).map { it.variants } shouldBe uncredited.map { listOf(it) }
        groupWorks(uncredited + credited).map { it.variants } shouldBe (uncredited + credited).map { listOf(it) }
    }

    @Test
    fun `unknown and contradictory authors cannot bridge confirmed matches`() {
        val first = variant(1, "火影忍者", author = "王小明")
        val unknown = variant(2, "Naruto", author = "Unknown")
        val latin = variant(3, "Naruto", author = "Jane Smith")
        val second = variant(4, "ナルト", author = "王小华")
        val firstMatch = variant(5, "Naruto", author = "王小明")
        val secondMatch = variant(6, "火影忍者", author = "王小華")

        val works = groupWorks(listOf(first, unknown, latin, second, firstMatch, secondMatch))

        works.map { it.variants } shouldBe listOf(listOf(first, firstMatch), listOf(unknown), listOf(latin), listOf(second, secondMatch))
    }

    @Test
    fun `conflicting artists stay separate and an unknown artist cannot bridge them`() {
        val first = variant(1, "Naruto", author = "A", artist = "王小明")
        val unknownArtist = variant(2, "Naruto", author = "A")
        val second = variant(3, "Naruto", author = "A", artist = "Jane Smith")
        val firstMatch = variant(4, "火影忍者", author = "A", artist = "王小明")
        val unknownAuthor = variant(5, "Naruto", artist = "Jane Smith")

        val works = groupWorks(listOf(first, unknownArtist, second, firstMatch, unknownAuthor))

        works.map { it.variants } shouldBe listOf(listOf(first, firstMatch), listOf(unknownArtist), listOf(second), listOf(unknownAuthor))
    }

    @Test
    fun `two editions from one source stay separate and preserve original order`() {
        val works = groupWorks(
            listOf(
                variant(1, "海风", language = "zh", author = "作者", sourceId = 7),
                variant(2, "海风", language = "zh", author = "作者", sourceId = 7),
                variant(3, "海风", language = "zh", author = "作者", sourceId = 8),
            ),
        )
        works.map { it.representative.manga.id } shouldBe listOf(1L, 2L, 3L)
        works.all { it.variants.size == 1 } shouldBe true
    }

    @Test
    fun `matching credits disambiguate another edition from the same source`() {
        val first = variant(1, "海風", author = "王小明", sourceId = 7)
        val differentWork = variant(2, "海风", author = "王小华", sourceId = 7)
        val firstMatch = variant(3, "海风", author = "王小明", sourceId = 8)

        groupWorks(listOf(first, differentWork, firstMatch)).map { it.variants } shouldBe
            listOf(listOf(first, firstMatch), listOf(differentWork))
    }

    @Test
    fun `indistinguishable editions from one source do not block other sources`() {
        val ambiguousFirst = variant(1, "海風", author = "王小明", sourceId = 7)
        val first = variant(2, "海风", author = "王小明", sourceId = 8)
        val ambiguousSecond = variant(3, "海风", author = "王小明", sourceId = 7)
        val second = variant(4, "海風", author = "王小明", sourceId = 9)

        groupWorks(listOf(ambiguousFirst, first, ambiguousSecond, second)).map { it.variants } shouldBe
            listOf(listOf(ambiguousFirst), listOf(first, second), listOf(ambiguousSecond))
    }

    @Test
    fun `interleaved cards and editions preserve input order and original keys`() {
        val first = variant(90, "海風", author = "王小明", sourceId = 7, url = "/shared")
        val other = variant(10, "山雨", author = "王小明")
        val conflicting = variant(30, "海风", author = "王小华")
        val match = variant(20, "海风", author = "王小明", sourceId = 8, url = "/shared")
        val duplicate = first.copy(manga = first.manga.copy(title = "Later result for the same edition"))

        val works = groupWorks(listOf(first, other, conflicting, match, duplicate))

        works.map { it.representative } shouldBe listOf(first, other, conflicting)
        works.first().variants shouldBe listOf(first, match)
        works.first().variants.map { it.key } shouldBe listOf(Triple(7L, "/shared", 90L), Triple(8L, "/shared", 20L))
    }

    @Test
    fun `cover prefers a real thumbnail then the Chinese edition`() {
        val english = variant(1, "Naruto", language = "en", author = "A", cover = null)
        val chinese = variant(2, "火影忍者", language = "zh", author = "A", cover = "https://example.test/zh.jpg")
        val works = groupWorks(listOf(english, chinese)).single()
        works.representative shouldBe english
        works.coverVariant.manga.url shouldBe "/2"
    }

    @Test
    fun `derivative signatures stay stable across scripts`() {
        derivativeSignature("Naruto: Side Story") shouldBe "sidestory"
        derivativeSignature("咒术回战") shouldBe ""
        derivativeSignature("咒術迴戰 番外") shouldBe "番外"
    }

    private fun variant(
        id: Long,
        title: String,
        language: String = "en",
        author: String? = null,
        artist: String? = null,
        sourceId: Long = id,
        cover: String? = "/cover/$id.jpg",
        url: String = "/$id",
    ): WorkVariant {
        val manga = Manga.create().copy(
            id = id,
            title = title,
            source = sourceId,
            url = url,
            author = author,
            artist = artist,
            thumbnailUrl = cover,
        )
        return WorkVariant(sourceId, "Source $sourceId", language, manga)
    }
}
