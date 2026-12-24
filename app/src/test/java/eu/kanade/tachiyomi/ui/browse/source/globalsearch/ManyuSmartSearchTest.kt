package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.work.ManyuWork
import eu.kanade.tachiyomi.ui.work.WorkVariant
import eu.kanade.tachiyomi.ui.work.chapterCountKey
import eu.kanade.tachiyomi.ui.work.canSelectInitialEdition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga

class ManyuSmartSearchTest {
    private fun item(name: String) = SManga.create().apply { title = name; url = "/$name" }
    private fun chapter(n: Int, label: String = "Chapter $n") = SChapter.create().apply {
        name = label
        url = "/$label"
        chapter_number = n.toFloat()
    }
    private fun variant(id: Long, name: String, author: String?) =
        WorkVariant(id, "test", "en", Manga.create().copy(id = id, title = name, url = "/$id", source = id, author = author))

    @Test
    fun explicitRetryRechecksMissesWhileTypingUsesCache() {
        assertFalse(canReuseSearch(500L, empty = true, debounce = false))
        assertTrue(canReuseSearch(500L, empty = true, debounce = true))
        assertTrue(canReuseSearch(500L, empty = false, debounce = false))
        assertFalse(canReuseSearch(120_000L, empty = false, debounce = true))
    }

    @Test
    fun outcastUsesChineseFirstAndKeepsSeparateStoriesApart() = runBlocking {
        val query = "一人之下"
        val names = SearchMetadata.resolve(query, false)
        assertEquals(query, preferredQuery(query, "all", names))
        assertEquals(query, preferredQuery(query, "zh-Hans", names))
        assertEquals("The Outcast", preferredQuery(query, "en", names))
        assertEquals(query, preferredQuery("Yi Ren Zhi Xia", "zh", names))
        assertFalse("异人" in names || "Weirdo" in names)
        assertEquals("進擊的巨人", fallbackQuery("进击的巨人", "进击的巨人", "zh", emptyList()))
        val en = variant(1, "The Outcast", null)
        val cn = variant(2, query, null).copy(language = "zh-Hans")
        val tw = variant(3, query, null).copy(language = "zh_Hant_TW")
        val other = variant(4, "一人之下番外·锈铁", null).copy(language = "zh")
        val hits = rankSearchWorks(query, listOf(en, tw, cn, other), names)
        // A Latin alias is no longer an exact match for a Chinese query: the Chinese
        // side story is probed before the English edition.
        assertEquals(1, hits.single { it.work.representative == en }.relevance)
        assertEquals(listOf(cn, tw, other), chapterProbeTargets(hits, emptySet(), emptyMap(), false))
        val counts = listOf(en, cn, tw, other).zip(listOf(700, 500, 600, 800)).associate { (v, n) -> v.chapterCountKey to n }
        val rows = catalogRows(hits, counts)
        assertEquals(listOf(cn, tw), rows.best.map { it.representative })
        assertEquals(setOf(en, other), rows.related.map { it.representative }.toSet())
        val empty = counts + (cn.chapterCountKey to 0) + (tw.chapterCountKey to 0)
        assertTrue(catalogRows(hits, empty).best.isEmpty())
        assertTrue(catalogRows(hits, empty, chineseQuery = true).best.isEmpty())
    }

    @Test
    fun chineseQueryKeepsEnglishEditionsOutOfBest() = runBlocking {
        val query = "一人之下"
        val names = SearchMetadata.resolve(query, false)
        val en = variant(1, "The Outcast", null)
        val cn = variant(2, query, null).copy(language = "zh")
        val hits = rankSearchWorks(query, listOf(en, cn), names)
        assertEquals(0, hits.single { it.work.representative == cn }.relevance)
        assertEquals(1, hits.single { it.work.representative == en }.relevance)

        val englishOnly = mapOf(en.chapterCountKey to 700, cn.chapterCountKey to 0)
        val rows = catalogRows(hits, englishOnly, chineseQuery = true)
        assertTrue(rows.best.isEmpty())
        assertEquals(en, rows.related.single().representative)
        assertEquals(query, hits.single { it.work.representative == cn }.work.cardTitle(englishOnly, preferChinese = true))

        val both = englishOnly + (cn.chapterCountKey to 500)
        val bothRows = catalogRows(hits, both, chineseQuery = true)
        assertEquals(cn, bothRows.best.single().representative)
        assertEquals(query, bothRows.best.single().cardTitle(both, preferChinese = true))
    }

    @Test
    fun lateChineseCatalogStillGetsCheckedAndCardUsesAvailableTitle() = runBlocking {
        val query = "一人之下"
        val en = variant(1, "The Outcast", "米二")
        val cn = variant(2, query, "米二").copy(language = "zh")
        val hits = rankSearchWorks(query, listOf(en, cn), SearchMetadata.resolve(query, false))
        val group = hits.single().work
        val early = mapOf(en.chapterCountKey to 500)
        assertEquals(listOf(cn), chapterProbeTargets(hits, early.keys, early, true))
        assertEquals("The Outcast", group.cardTitle(early + (cn.chapterCountKey to 0)))
        assertEquals(query, group.cardTitle(early + (cn.chapterCountKey to 400)))
        assertTrue(chapterProbeTargets(hits, emptySet(), mapOf(cn.chapterCountKey to 1), true).isEmpty())
    }

    @Test
    fun multilingualLookupDoesNotStopAtAnEnglishAliasOrDuplicateRequests() = runBlocking {
        val q = "一人之下"
        val names = SearchMetadata.resolve(q, false)
        val fallback = fallbackQuery(q, q, "all", names)
        val calls = mutableListOf<Pair<String, Int>>()
        val hits = collectSearchPages(q, q, names, SearchBudget(), fallback, true) { text, page ->
            calls.add(text to page)
            MangasPage(listOf(item(if (page == 1) "The Outcast" else q)), true)
        }
        assertEquals(listOf(q to 1, q to 2), calls)
        assertEquals(q, hits.titles.first().title)
        calls.clear()
        collectSearchPages(q, q, names, SearchBudget(), fallback, true) { text, page ->
            calls.add(text to page)
            MangasPage(if (text == q) emptyList() else listOf(item(text)), text != q)
        }
        assertEquals(listOf(q to 1, "The Outcast" to 1), calls)
        calls.clear()
        collectSearchPages(q, q, names, SearchBudget(), fallback, true) { text, page ->
            calls.add(text to page)
            MangasPage(listOf(item("The Outcast")), false)
        }
        assertEquals(listOf(q to 1), calls)
    }

    @Test
    fun slimeShortTitleSkipsEmptyEditions() = runBlocking {
        val query = "转生成史莱姆"
        val aliases = SearchMetadata.resolve(query, false)
        val main = "关于我转生后成为史莱姆的那件事"
        assertEquals(main, preferredQuery(query, "zh", aliases))
        assertEquals("転生したらスライムだった件", preferredQuery(query, "ja", aliases))
        val entries = listOf(
            variant(1, main, null),
            variant(2, "關於我轉生後成為史萊姆的那件事", null),
            variant(3, main, null),
            variant(4, "关于我转生变成史莱姆这档事 异闻", null),
        )
        val hits = rankSearchWorks(query, entries, aliases)
        assertEquals(3, hits.count { it.relevance == 0 })
        val counts = entries.zip(listOf(0, 0, 130, 150)).associate { (v, count) -> v.chapterCountKey to count }
        val rows = catalogRows(hits, counts)
        assertEquals(3L, rows.best.single().representative.sourceId)
        assertEquals(4L, rows.related.single().representative.sourceId)
        assertTrue(rows.pending.isEmpty())
    }

    @Test
    fun zeroDoesNotStandForFailureOrUnprobedEdition() {
        val a = variant(1, "A", "Author")
        val b = variant(2, "A", "Author")
        val grouped = SearchWork(ManyuWork(listOf(a, b)), 0)
        val partial = mapOf(a.chapterCountKey to 0)
        assertEquals(listOf(grouped.work), catalogRows(listOf(grouped), partial).pending)
        val empty = partial + (b.chapterCountKey to 0)
        assertTrue(orderWorksByChapters(listOf(grouped), empty).isEmpty())
        assertEquals(7, grouped.catalogCount(partial + (b.chapterCountKey to 7)))
    }

    @Test
    fun fuzzyResultsFillTheSlotsOfEmptyHitsWithinBudget() {
        val works = (1L..24L).map { SearchWork(ManyuWork(listOf(variant(it, "A$it", null))), 3) }
        val first = chapterProbeTargets(works, emptySet(), emptyMap(), true)
        assertEquals(12, first.size)
        val empty = first.associate { it.chapterCountKey to 0 }
        val extra = chapterProbeTargets(works, empty.keys, empty, true)
        assertEquals((13L..18L).toList(), extra.map { it.sourceId })
        val checked = empty + extra.associate { it.chapterCountKey to 0 }
        assertTrue(chapterProbeTargets(works, checked.keys, checked, true).isEmpty())
        val rows = catalogRows(works, empty + (extra.first().chapterCountKey to 10))
        assertEquals(13L, rows.related.single().representative.sourceId)
        assertEquals(11, rows.pending.size)
    }

    @Test
    fun exactMatchesProbeBeforeFuzzyAndDynamicBudgetDoesNotFlagValidFirstPage() = runBlocking {
        val fuzzy = SearchWork(ManyuWork(listOf(variant(1, "Fuzzy", null))), 3)
        val exact = SearchWork(ManyuWork(listOf(variant(2, "Exact", null))), 0)
        val targets = chapterProbeTargets(listOf(fuzzy, exact), emptySet(), emptyMap(), settled = false)
        assertEquals(listOf(2L, 1L), targets.map { it.sourceId })

        assertEquals(8, searchExtraBudget(queryLength = 3, onlineSources = 2))
        assertEquals(20, searchExtraBudget(queryLength = 3, onlineSources = 10))
        assertEquals(24, searchExtraBudget(queryLength = 3, onlineSources = 30))
        assertEquals(2, searchExtraBudget(queryLength = 1, onlineSources = 1))

        val hits = collectSearchPages("目标", "目标", emptyList(), SearchBudget(0)) { _, _ ->
            MangasPage(listOf(item("相关作品")), hasNextPage = true)
        }
        assertEquals(1, hits.titles.size)
        assertFalse(hits.incomplete)
    }

    @Test
    fun offlineAliasesAndIdentity() = runBlocking {
        val names = SearchMetadata.resolve("我獨自升級", false)
        assertEquals("나 혼자만 레벨업", preferredQuery("我独自升级", "ko", names))
        assertEquals("俺だけレベルアップな件", preferredQuery("我独自升级", "ja", names))
        assertEquals("Solo Leveling", preferredQuery("我独自升级", "en", names))
        val variants = listOf(
            variant(1, "我独自升级", "Author"),
            variant(2, "Solo Leveling", "Author"),
            variant(3, "Solo Leveling: Ragnarok", "Author"),
            variant(4, "Solo Leveling", null),
            variant(5, "Solo Leveling", "Different"),
        )
        val results = rankSearchWorks("我独自升级", variants, names)
        assertEquals(4, results.size)
        assertTrue(results.single { it.work.sourceCount == 2 }.work.canSelectInitialEdition())
        assertTrue(results.last().relevance > 0)
    }

    @Test
    fun ambiguousMetadataAndSequelsDoNotExpand() {
        val original = """{"id":1,"title":{"native":"작품","english":"Story"},"synonyms":["故事"]}"""
        val sequel = """{"id":2,"title":{"english":"Story II"},"synonyms":["故事 第二部"]}"""
        fun read(json: String) = SearchMetadata.parse("故事", """{"data":{"Page":{"media":[$json]}}}""")
        assertTrue(read(sequel).isEmpty())
        assertTrue(read("$original," + original.replace("\"id\":1", "\"id\":3")).isEmpty())
        assertEquals(listOf("작품", "Story", "故事"), read("$sequel,$original"))
    }

    @Test
    fun fallbackToOriginalIfLocalizedQueryMisses() = runBlocking {
        val calls = mutableListOf<String>()
        val hits = collectSearchPages("神之塔", "Tower of God", emptyList(), SearchBudget()) { query, _ ->
            calls.add(query)
            MangasPage(if (query == "神之塔") listOf(item(query)) else emptyList(), false)
        }
        assertEquals(listOf("Tower of God", "神之塔"), calls)
        assertEquals("神之塔", hits.titles.single().title)
    }

    @Test
    fun lateExactMatchSurvivesStorageCap() = runBlocking {
        val pages = mutableListOf<Int>()
        val hits = collectSearchPages("目标", "目标", emptyList(), SearchBudget()) { _, page ->
            pages.add(page)
            if (page == 1) MangasPage((1..64).map { item("杂项$it") }, true) else MangasPage(listOf(item("目标")), true)
        }
        assertEquals(listOf(1, 2), pages)
        assertEquals(60, hits.titles.size)
        assertEquals("目标", hits.titles.first().title)
    }

    @Test
    fun repeatedPageAndSharedBudgetStopRequests() = runBlocking {
        var calls = 0
        val budget = SearchBudget(1)
        repeat(3) {
            val hits = collectSearchPages("目标", "目标", emptyList(), budget) { _, _ ->
                calls++
                MangasPage(listOf(item("其他")), true)
            }
            assertEquals(1, hits.titles.size)
        }
        assertEquals(4, calls)
    }

    @Test
    fun partialFailureKeepsTitlesAndCancellationPropagates() {
        val hits = runBlocking {
            collectSearchPages("目标", "目标", emptyList(), SearchBudget()) { _, page ->
                if (page > 1) error("offline")
                MangasPage(listOf(item("之前的结果")), true)
            }
        }
        assertTrue(hits.incomplete)
        assertEquals(1, hits.titles.size)
        assertThrows(CancellationException::class.java) {
            runBlocking { collectSearchPages("a", "a", emptyList(), SearchBudget()) { _, _ -> throw CancellationException() } }
        }
    }

    @Test
    fun traditionalMetadataCanBridgeAnEmptyPrimaryPage() {
        val body = """{"data":{"Page":{"media":[]},"other":{"media":[{"id":105398,"title":{"native":"나 혼자만 레벨업","english":"Solo Leveling"},"synonyms":["我獨自升級"]}]}}}"""
        val names = SearchMetadata.parse("我独自升级", body)
        assertEquals("나 혼자만 레벨업", preferredQuery("我独自升级", "ko", names))
        assertEquals("Solo Leveling", preferredQuery("我独自升级", "en", names))
    }

    @Test
    fun incompleteAndDuplicateFirstChapters() {
        val chapters = listOf(chapter(40), chapter(3, "Extra 3"), chapter(2), chapter(1))
        val summary = summarizeCatalog("Series", chapters)
        assertEquals(2, summary.consecutive)
        assertTrue(summary.uniqueStart)
        assertEquals("Chapter 1", summary.opening?.name)
        assertFalse(summarizeCatalog("Series", chapters + chapter(1)).uniqueStart)
        assertFalse(summarizeCatalog("Series", listOf(chapter(5))).uniqueStart)
    }


}
