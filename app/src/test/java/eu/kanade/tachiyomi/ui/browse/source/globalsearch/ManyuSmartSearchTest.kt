package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.work.ManyuWork
import eu.kanade.tachiyomi.ui.work.WorkVariant
import eu.kanade.tachiyomi.ui.work.chapterCountKey
import eu.kanade.tachiyomi.ui.work.canSelectInitialEdition
import eu.kanade.tachiyomi.ui.work.stripCatalogTags
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalSource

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
        assertEquals(listOf(cn, tw, other, en), chapterProbeTargets(hits, emptySet(), emptyMap(), false))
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
    fun chineseFallbackUsesTraditionalBeforeExtraPrimaryPagesAndNeverFallsBackToEnglish() = runBlocking {
        val outcast = "一人之下"
        val outcastNames = SearchMetadata.resolveChineseOnly(outcast)
        assertTrue(outcastNames.all { it != "The Outcast" && it != "Yi Ren Zhi Xia" })
        assertEquals(outcast, fallbackQuery(outcast, outcast, "all", SearchMetadata.resolve(outcast, false)))

        val titan = "进击的巨人"
        val tradTitan = fallbackQuery(titan, titan, "zh", emptyList())
        assertEquals("進擊的巨人", tradTitan)
        assertEquals("進擊的巨人", fallbackQuery(titan, titan, "all", SearchMetadata.resolve(titan, false)))

        // When Simplified page 1 returns unrelated results with hasNextPage = true, try Traditional
        // page 1 before spending budget on Simplified page 2.
        val calls = mutableListOf<Pair<String, Int>>()
        val hits = collectSearchPages(titan, titan, emptyList(), SearchBudget(), tradTitan, preferHan = true) { text, page ->
            calls.add(text to page)
            if (text == titan) {
                MangasPage(listOf(item("无关作品$page")), hasNextPage = true)
            } else {
                MangasPage(listOf(item(tradTitan)), hasNextPage = false)
            }
        }
        assertEquals(listOf(titan to 1, tradTitan to 1), calls)
        assertEquals(tradTitan, hits.titles.first().title)
    }

    @Test
    fun chineseQueriesStrictlyFilterToSimplifiedAndTraditionalSources() {
        fun fakeSource(id: Long, lang: String): Source = mockk<Source>().apply {
            every { this@apply.id } returns id
            every { this@apply.lang } returns lang
            every { this@apply.name } returns "S$id-$lang"
        }
        val local = fakeSource(LocalSource.ID, "other")
        val zh = fakeSource(1L, "zh")
        val zhHans = fakeSource(2L, "zh-Hans")
        val zhHant = fakeSource(3L, "zh-Hant")
        val zhTw = fakeSource(4L, "zh_TW")
        val all = fakeSource(5L, "all")
        val en = fakeSource(6L, "en")
        val ja = fakeSource(7L, "ja")
        val ko = fakeSource(8L, "ko")
        val sources = listOf(local, zh, zhHans, zhHant, zhTw, all, en, ja, ko)

        assertEquals(
            listOf(local, zh, zhHans, zhHant, zhTw),
            filterSourcesForQuery("鬼灭之刃", sources),
        )
        assertEquals(
            listOf(local, zh, zhHans, zhHant, zhTw),
            filterSourcesForQuery("鬼滅之刃", sources),
        )
        assertEquals(
            listOf(local, zh, zhHans, zhHant, zhTw, all),
            filterSourcesForQuery("一人之下", sources, includeAllForHan = true),
        )
        assertEquals(
            listOf(local, all, ja),
            filterSourcesForQuery("ワンピース", sources),
        )
        assertEquals(
            listOf(local, all, ko),
            filterSourcesForQuery("나 혼자만 레벨업", sources),
        )
        assertEquals(sources, filterSourcesForQuery("One Piece", sources))
    }

    @Test
    fun manualExpandToAllSourcesOnlyAddsEnabledAllSourcesAndKeepsChineseQuery() {
        fun fakeSource(id: Long, lang: String): Source = mockk<Source>().apply {
            every { this@apply.id } returns id
            every { this@apply.lang } returns lang
            every { this@apply.name } returns "S$id-$lang"
        }
        val local = fakeSource(LocalSource.ID, "other")
        val zh = fakeSource(1L, "zh")
        val allLower = fakeSource(2L, "all")
        val allUpper = fakeSource(3L, "ALL")
        val en = fakeSource(4L, "en")
        val ja = fakeSource(5L, "ja")
        val ko = fakeSource(6L, "ko")
        val enabled = listOf(local, zh, allLower, allUpper, en, ja, ko)

        // Default remains strictly zh* + local.
        assertEquals(listOf(local, zh), filterSourcesForQuery("一人之下", enabled))
        // Manual expand adds enabled `all` sources only, never en/ja/ko.
        assertEquals(listOf(local, zh, allLower, allUpper), filterSourcesForQuery("一人之下", enabled, includeAllForHan = true))
        // Without zh* or all sources, expansion never leaks to en/ja/ko.
        assertEquals(listOf(local), filterSourcesForQuery("一人之下", listOf(local, en, ja, ko), includeAllForHan = true))
        // Without zh* sources, expansion can still search enabled `all` sources only.
        assertEquals(listOf(allLower), filterSourcesForQuery("一人之下", listOf(allLower, en, ja), includeAllForHan = true))

        // Expanded `all` queries must still use the original Chinese query and never inject "The Outcast".
        val chineseNames = SearchMetadata.resolveChineseOnly("一人之下")
        assertTrue(chineseNames.none { it.equals("The Outcast", ignoreCase = true) })
        assertEquals("一人之下", preferredQuery("一人之下", "all", chineseNames))
        assertEquals("一人之下", preferredQuery("一人之下", "ALL", chineseNames))
        assertEquals("一人之下", fallbackQuery("一人之下", "一人之下", "all", chineseNames))
        assertEquals("转生成史莱姆", preferredQuery("转生成史莱姆", "all", SearchMetadata.resolveChineseOnly("转生成史莱姆")))

        // Even if an expanded `all` source returns "The Outcast", Chinese-only aliases keep it out of best/related.
        val allChineseHit = variant(10, "一人之下", null).copy(language = "all")
        val allEnglishNoise = variant(11, "The Outcast", null).copy(language = "all")
        val expandedRanked = rankSearchWorks("一人之下", listOf(allEnglishNoise, allChineseHit), chineseNames)
        assertEquals(0, expandedRanked.single { it.work.representative == allChineseHit }.relevance)
        assertEquals(4, expandedRanked.single { it.work.representative == allEnglishNoise }.relevance)

        // Disabled/filtered-out sources, extension filters, and normal search are unaffected.
        assertEquals(2, countEnabledAllSources("一人之下", enabled, workSearch = true, extensionFilter = null))
        assertEquals(0, countEnabledAllSources("一人之下", listOf(local, zh, en), workSearch = true, extensionFilter = null))
        assertEquals(0, countEnabledAllSources("一人之下", enabled, workSearch = true, extensionFilter = "pkg.ext"))
        assertEquals(0, countEnabledAllSources("一人之下", enabled, workSearch = false, extensionFilter = null))
        assertEquals(0, countEnabledAllSources("One Piece", enabled, workSearch = true, extensionFilter = null))
        assertEquals(0, countEnabledAllSources("鬼滅の刃", enabled, workSearch = true, extensionFilter = null))
    }

    @Test
    fun expandStateResetsOnQueryChangeAndPreservesExistingResultsWithoutRequeryingSucceededSources() {
        fun fakeSource(id: Long, lang: String): Source = mockk<Source>().apply {
            every { this@apply.id } returns id
            every { this@apply.lang } returns lang
            every { this@apply.name } returns "S$id-$lang"
        }
        val local = fakeSource(LocalSource.ID, "other")
        val zhHit = fakeSource(1L, "zh")
        val zhEmpty = fakeSource(2L, "zh-Hant")
        val zhPartial = fakeSource(3L, "zh")
        val zhFailed = fakeSource(4L, "zh")
        val zhStillLoading = fakeSource(5L, "zh")
        val allNew = fakeSource(6L, "all")

        val hitManga = Manga.create().copy(id = 101L, title = "一人之下", url = "/101", source = zhHit.id)
        val partialManga = Manga.create().copy(id = 102L, title = "一人之下", url = "/102", source = zhPartial.id)
        val localResult = SearchItemResult.Success(emptyList())
        val zhHitResult = SearchItemResult.Success(listOf(hitManga))
        val zhEmptyResult = SearchItemResult.Success(emptyList())
        val zhPartialResult = SearchItemResult.Success(listOf(partialManga), incomplete = true)
        val zhFailedResult = SearchItemResult.Error(IllegalStateException("timeout"))

        val existing = mapOf(
            local to localResult,
            zhHit to zhHitResult,
            zhEmpty to zhEmptyResult,
            zhPartial to zhPartialResult,
            zhFailed to zhFailedResult,
            zhStillLoading to SearchItemResult.Loading,
        )
        val expandedSources = listOf(local, zhHit, zhEmpty, zhPartial, zhFailed, zhStillLoading, allNew)

        val merged = buildInitialSearchItems(
            sources = expandedSources,
            existing = existing,
            sameQuery = true,
            workSearch = true,
            preserveExisting = true,
            reusableCached = { null },
        )
        // Existing completed results (non-empty, empty, partial, error) are kept; only still-loading and new `all` fetch.
        assertEquals(localResult, merged[local])
        assertEquals(zhHitResult, merged[zhHit])
        assertEquals(zhEmptyResult, merged[zhEmpty])
        assertEquals(zhPartialResult, merged[zhPartial])
        assertEquals(zhFailedResult, merged[zhFailed])
        assertEquals(SearchItemResult.Loading, merged[zhStillLoading])
        assertEquals(SearchItemResult.Loading, merged[allNew])
        assertEquals(listOf(zhStillLoading, allNew), expandedSources.filter { merged[it] == SearchItemResult.Loading })

        // Normal (non-work) search keeps its exact existing behavior.
        val normalSearch = buildInitialSearchItems(
            sources = listOf(zhHit, allNew),
            existing = mapOf(zhHit to zhHitResult),
            sameQuery = true,
            workSearch = false,
            preserveExisting = false,
            reusableCached = { null },
        )
        assertEquals(zhHitResult, normalSearch[zhHit])
        assertEquals(SearchItemResult.Loading, normalSearch[allNew])

        // Expansion state resets when keyword changes, persists on same-query retry, and stays off for extensionFilter/normal search.
        assertTrue(resolveIncludeAllForSearch("一人之下", sameQuery = true, currentIncludeAll = false, expandToAll = true, workSearch = true, extensionFilter = null))
        assertTrue(resolveIncludeAllForSearch("一人之下", sameQuery = true, currentIncludeAll = true, expandToAll = false, workSearch = true, extensionFilter = null))
        assertFalse(resolveIncludeAllForSearch("海贼王", sameQuery = false, currentIncludeAll = true, expandToAll = false, workSearch = true, extensionFilter = null))
        assertFalse(resolveIncludeAllForSearch("海贼王", sameQuery = false, currentIncludeAll = true, expandToAll = true, workSearch = true, extensionFilter = null))
        assertFalse(resolveIncludeAllForSearch("一人之下", sameQuery = true, currentIncludeAll = false, expandToAll = true, workSearch = true, extensionFilter = "pkg.ext"))
        assertFalse(resolveIncludeAllForSearch("一人之下", sameQuery = true, currentIncludeAll = false, expandToAll = true, workSearch = false, extensionFilter = null))
        assertFalse(resolveIncludeAllForSearch("One Piece", sameQuery = true, currentIncludeAll = false, expandToAll = true, workSearch = true, extensionFilter = null))
    }

    @Test
    fun expandEntryVisibilityCoversMissingChineseEmptyAndPopulatedResults() {
        // Missing Chinese sources + enabled all sources -> visible.
        assertTrue(
            SearchViewModel.State(
                submittedQuery = "一人之下",
                missingChineseSources = true,
                availableAllSources = 1,
                includeAllSources = false,
            ).canExpandToAllSources,
        )
        // Empty Chinese results + enabled all sources -> visible.
        assertTrue(
            SearchViewModel.State(
                submittedQuery = "一人之下",
                missingChineseSources = false,
                availableAllSources = 2,
                includeAllSources = false,
            ).canExpandToAllSources,
        )
        // Already expanded -> hidden.
        assertFalse(
            SearchViewModel.State(
                submittedQuery = "一人之下",
                availableAllSources = 2,
                includeAllSources = true,
            ).canExpandToAllSources,
        )
        // No enabled all sources -> hidden.
        assertFalse(
            SearchViewModel.State(
                submittedQuery = "一人之下",
                missingChineseSources = true,
                availableAllSources = 0,
                includeAllSources = false,
            ).canExpandToAllSources,
        )
        // Non-Han or blank query -> hidden.
        assertFalse(
            SearchViewModel.State(
                submittedQuery = "One Piece",
                availableAllSources = 2,
                includeAllSources = false,
            ).canExpandToAllSources,
        )
        assertFalse(
            SearchViewModel.State(
                submittedQuery = "",
                availableAllSources = 2,
                includeAllSources = false,
            ).canExpandToAllSources,
        )
    }

    @Test
    fun sourceHealthDeprioritizesFailingAndSlowSources() {
        fun fakeSource(id: Long, lang: String = "zh"): Source = mockk<Source>().apply {
            every { this@apply.id } returns id
            every { this@apply.lang } returns lang
            every { this@apply.name } returns "S$id"
        }
        val dead = fakeSource(1L, "zh")
        val slow = fakeSource(2L, "zh")
        val fast = fakeSource(3L, "zh")
        val local = fakeSource(LocalSource.ID, "other")
        val health = SourceSearchHealth()
        health.recordFailure(dead.id, nowMs = 10_000L)
        health.recordFailure(dead.id, nowMs = 15_000L)
        health.recordSuccess(slow.id, elapsedMs = 4_500L, nowMs = 15_000L)
        health.recordSuccess(fast.id, elapsedMs = 250L, nowMs = 15_000L)

        val ordered = orderSourcesForSearch(
            sources = listOf(dead, slow, fast, local),
            query = "海贼王",
            pinnedSources = emptySet(),
            health = health,
            nowMs = 20_000L,
        )
        assertEquals(listOf(local, fast, slow, dead), ordered)
    }

    @Test
    fun broadShortQueryAndUnrelatedPagesStopExtraPagination() = runBlocking {
        // Broad 2-char query with >= 4 relevant hits on page 1 stops without fetching page 2.
        val broadCalls = mutableListOf<Int>()
        collectSearchPages("转生", "转生", emptyList(), SearchBudget()) { _, page ->
            broadCalls.add(page)
            MangasPage((1..5).map { item("转生冒险$it") }, hasNextPage = true)
        }
        assertEquals(listOf(1), broadCalls)

        // Two consecutive unrelated pages skip page 3.
        val noisyCalls = mutableListOf<Int>()
        collectSearchPages("绝世神作", "绝世神作", emptyList(), SearchBudget()) { _, page ->
            noisyCalls.add(page)
            MangasPage(listOf(item("完全无关第${page}页")), hasNextPage = true)
        }
        assertEquals(listOf(1, 2), noisyCalls)

        // Single-character unrelated titles do not count as relevant hits for multi-char queries.
        val singleCharNoiseCalls = mutableListOf<Int>()
        collectSearchPages("进击的巨人", "进击的巨人", emptyList(), SearchBudget()) { _, page ->
            singleCharNoiseCalls.add(page)
            MangasPage(listOf(item("的"), item("之"), item("人")), hasNextPage = true)
        }
        assertEquals(listOf(1, 2), singleCharNoiseCalls)
    }

    @Test
    fun catalogNoiseTagsAreStrippedWithoutDroppingDerivativeMarkers() {
        assertEquals("一人之下", stripCatalogTags("[全彩] 一人之下（连载中）"))
        assertEquals("鬼灭之刃", stripCatalogTags("【國漫】鬼灭之刃 [高清無修]"))
        assertEquals("一人之下（外传）", stripCatalogTags("一人之下（外传）"))
        assertEquals("小辣椒与萝卜头 (Pepper&Carrot)", stripCatalogTags("小辣椒与萝卜头 (Pepper&Carrot)"))

        val tagged = variant(1, "[全彩] 一人之下（连载中）", null).copy(language = "zh")
        val sideStory = variant(2, "【连载】一人之下（外传）", null).copy(language = "zh")
        val hits = rankSearchWorks("一人之下", listOf(sideStory, tagged))
        assertEquals(0, hits.single { it.work.representative == tagged }.relevance)
        assertEquals(1, hits.single { it.work.representative == sideStory }.relevance)
    }

    @Test
    fun chapterProbeAppliesPerTitleQuotaAndUnblocksBeforeSettled() {
        val sameTitle = (1L..6L).map {
            SearchWork(ManyuWork(listOf(variant(it, "海贼王", null).copy(language = "zh"))), 0)
        }
        val other1 = SearchWork(ManyuWork(listOf(variant(7L, "海贼王 番外", null).copy(language = "zh"))), 1)
        val other2 = SearchWork(ManyuWork(listOf(variant(8L, "航海王剧场版", null).copy(language = "zh"))), 1)

        // Pre-settled allows 6 targets, and caps duplicate same-title cards at 3 in pass 1 so other works get probed.
        val targets = chapterProbeTargets(sameTitle + other1 + other2, emptySet(), emptyMap(), settled = false)
        assertEquals(6, targets.size)
        assertTrue(other1.work.representative in targets)
        assertTrue(other2.work.representative in targets)
        assertEquals(listOf(1L, 2L, 3L, 7L, 8L), targets.take(5).map { it.sourceId })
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
