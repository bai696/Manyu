package eu.kanade.presentation.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.kanade.presentation.browse.components.GlobalSearchCardRow
import eu.kanade.presentation.browse.components.GlobalSearchErrorResultItem
import eu.kanade.presentation.browse.components.GlobalSearchLoadingResultItem
import eu.kanade.presentation.browse.components.GlobalSearchResultItem
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.ManyuChapterCounts
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.ManyuSearchHit
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.ManyuSearchResults
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.SearchItemResult
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.SearchWork
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.SearchViewModel
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.catalogCount
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.chapterProbeTargets
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.hasSameRankedInput
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.rankSearchWorks
import eu.kanade.tachiyomi.ui.home.ManyuBookCard
import eu.kanade.tachiyomi.ui.home.ManyuCategory
import eu.kanade.tachiyomi.ui.home.ManyuCategoryResults
import eu.kanade.tachiyomi.ui.home.ManyuEmptyState
import eu.kanade.tachiyomi.ui.home.ManyuSectionHeading
import eu.kanade.tachiyomi.ui.work.chapterCountKey
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.presentation.core.components.material.Scaffold

@Composable
internal fun GlobalSearchScreen(
    state: SearchViewModel.State,
    navigateUp: (() -> Unit)?,
    browseCategory: ((ManyuCategory) -> Flow<ManyuCategoryResults>)?,
    onChangeSearchQuery: (String?) -> Unit,
    onSearch: (String) -> Unit,
    onExpandToAllSources: () -> Unit = {},
    onClearHistory: () -> Unit,
    onClickItem: (Manga) -> Unit,
) {
    Scaffold(
        topBar = { scrollBehavior ->
            SearchToolbar(
                searchQuery = state.searchQuery,
                onClickCloseSearch = navigateUp ?: { onChangeSearchQuery("") },
                autoFocus = false,
                navigateUp = navigateUp,
                onChangeSearchQuery = onChangeSearchQuery,
                onSearch = onSearch,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        // Ranking thousands of titles is not cheap: keep the previous result on screen and
        // recompute off the main thread whenever the source results change, so typing and
        // scrolling stay responsive while more sources report in.
        val searching = state.preparingSearch || state.progress < state.total
        var result by remember(state.submittedQuery) {
            mutableStateOf<Triple<Map<Source, SearchItemResult>, List<String>, List<SearchWork>>?>(null)
        }
        val hits = result?.third.orEmpty()
        val ranking = result?.first !== state.items || result?.second != state.searchAliases
        LaunchedEffect(state.items, state.submittedQuery, state.searchAliases) {
            val query = state.submittedQuery
            val snapshot = state.items
            val aliases = state.searchAliases
            val previous = result
            if (query.isEmpty() || snapshot.values.none { it is SearchItemResult.Success && !it.isEmpty }) {
                result = Triple(snapshot, aliases, emptyList())
                return@LaunchedEffect
            }
            if (previous != null && previous.second == aliases && hasSameRankedInput(previous.first, snapshot)) {
                result = Triple(snapshot, aliases, previous.third)
                return@LaunchedEffect
            }
            val ranked = withContext(Dispatchers.Default) {
                rankSearchWorks(
                    query,
                    snapshot.flatMap { (source, item) ->
                        (item as? SearchItemResult.Success)?.result.orEmpty()
                            .map { ManyuSearchHit(source, it).asVariant() }
                    },
                    aliases,
                )
            }
            result = Triple(snapshot, aliases, ranked)
        }
        val checkRound = state.checkRound
        var chapterCounts by remember(state.submittedQuery, checkRound) { mutableStateOf<Map<String, Int>>(emptyMap()) }
        val latestHits by rememberUpdatedState(hits)
        val settled by rememberUpdatedState(!searching && !ranking)
        val latestItems by rememberUpdatedState(state.items)
        // One job per query. A slow search must not block the first directory checks,
        // and an arriving batch must not cancel or duplicate work already in flight.
        LaunchedEffect(state.submittedQuery, checkRound) {
            kotlinx.coroutines.delay(450)
            val attempted = mutableSetOf<String>()
            supervisorScope {
                snapshotFlow { Triple(latestHits, settled, chapterCounts) }.collect { (batch, complete, counts) ->
                    val sources = latestItems.keys.associateBy { it.id }
                    for (variant in chapterProbeTargets(batch, attempted, counts, complete)) {
                        val source = sources[variant.sourceId] ?: continue
                        val key = variant.chapterCountKey
                        if (!attempted.add(key)) continue
                        launch {
                            val count = ManyuChapterCounts.known(variant, source)?.count
                                ?: ManyuChapterCounts.load(source, variant)
                            if (count != null && latestItems.keys.any { it === source }) {
                                chapterCounts = chapterCounts + (key to count)
                            }
                        }
                    }
                }
            }
        }
        val noChapters = hits.isNotEmpty() && hits.all { it.catalogCount(chapterCounts) == 0 }
        var categoryName by rememberSaveable { mutableStateOf<String?>(null) }
        val category = ManyuCategory.entries.firstOrNull { it.name == categoryName }
        var retry by remember { mutableIntStateOf(0) }
        val categoryResults = if (browseCategory != null && category != null) {
            key(category, retry) {
                val request = remember(browseCategory) { browseCategory(category) }
                request.collectAsStateWithLifecycle(initialValue = ManyuCategoryResults()).value
            }
        } else {
            null
        }
        LazyColumn(contentPadding = paddingValues) {
            if (searching) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (state.submittedQuery.isEmpty() && state.recentSearches.isNotEmpty()) {
                item {
                    ManyuSectionHeading("最近搜索")
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.recentSearches) { query ->
                            TextButton(onClick = { onSearch(query) }) { Text(query, maxLines = 1) }
                        }
                    }
                    TextButton(onClick = onClearHistory, Modifier.padding(horizontal = 20.dp)) { Text("清空") }
                }
            }
            if (browseCategory != null) {
                item {
                    ManyuSectionHeading("漫画分类")
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item {
                            FilterChip(
                                selected = category == null,
                                onClick = { categoryName = null },
                                label = { Text("清除分类") },
                            )
                        }
                        items(ManyuCategory.entries) { item ->
                            FilterChip(
                                selected = category == item,
                                onClick = { categoryName = item.name },
                                label = { Text(item.label) },
                            )
                        }
                    }
                }
                if (category != null && categoryResults != null) item(key = category.name) {
                    CategoryResults(category, categoryResults, onClickItem, onRetry = { retry++ })
                }
            }
            val failed = state.items.values.any {
                it is SearchItemResult.Error || (it is SearchItemResult.Success && it.incomplete)
            }
            val expandAllPrimaryLabel = "扩大到多语言来源（${state.availableAllSources}）"
            val expandAllInlineLabel = "扩大到已启用的多语言来源（${state.availableAllSources}，仍用中文原词）"
            if (noChapters && !searching && !ranking) {
                item {
                    ManyuEmptyState(
                        "暂未找到有章节的作品",
                        if (failed) "部分结果未加载完成。" else "匹配的作品目前没有可用章节。",
                        action = "重新检查",
                        onAction = { onSearch(state.submittedQuery) },
                    )
                }
                if (state.canExpandToAllSources) {
                    item {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = onExpandToAllSources) { Text(expandAllInlineLabel) }
                        }
                    }
                }
            } else if (hits.isNotEmpty()) {
                if (!searching && !ranking && failed) item {
                    TextButton(onClick = { onSearch(state.submittedQuery) }) { Text("部分结果未加载，点击重试") }
                }
                if (!state.preparingSearch && state.canExpandToAllSources) item {
                    TextButton(
                        onClick = onExpandToAllSources,
                        modifier = Modifier.padding(horizontal = 20.dp),
                    ) { Text(expandAllInlineLabel) }
                }
                item {
                    ManyuSearchResults(
                        query = state.submittedQuery,
                        results = hits,
                        onOpen = onClickItem,
                        chapterCounts = chapterCounts,
                        searching = searching || ranking,
                    )
                }
            } else if (!searching && !ranking && state.submittedQuery.isNotEmpty()) {
                item {
                    if (state.missingChineseSources) {
                        ManyuEmptyState(
                            "未启用中文图源",
                            if (state.canExpandToAllSources) {
                                "默认仅查询简体或繁体中文图源；可在「来源」中启用中文图源，或手动扩大到已启用的多语言来源（仍用中文原词）。"
                            } else {
                                "搜索中文时仅查询简体或繁体中文图源，请先在「来源」中启用中文图源。"
                            },
                            action = expandAllPrimaryLabel.takeIf { state.canExpandToAllSources },
                            onAction = onExpandToAllSources,
                        )
                    } else {
                        ManyuEmptyState(
                            "暂无搜索结果",
                            when {
                                failed -> "部分搜索未完成，请重试或换一个作品名。"
                                state.canExpandToAllSources -> "中文图源未找到结果，可手动扩大到已启用的多语言来源（仍用中文原词）或换一个作品名重试。"
                                else -> "请换一个作品名重试。"
                            },
                            action = when {
                                failed -> "重试"
                                state.canExpandToAllSources -> expandAllPrimaryLabel
                                else -> null
                            },
                            onAction = {
                                if (failed) onSearch(state.submittedQuery) else onExpandToAllSources()
                            },
                        )
                    }
                }
                if (!state.missingChineseSources && failed && state.canExpandToAllSources) {
                    item {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = onExpandToAllSources) { Text(expandAllInlineLabel) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryResults(
    category: ManyuCategory,
    result: ManyuCategoryResults,
    onClickItem: (Manga) -> Unit,
    onRetry: () -> Unit,
) {
    ManyuSectionHeading(category.label)
    if (result.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    when {
        result.loading && result.works.isEmpty() -> {
            Text("正在加载分类", Modifier.padding(horizontal = 20.dp))
        }
        result.works.isEmpty() -> ManyuEmptyState(
            result.emptyTitle,
            when {
                result.failed > 0 -> "部分请求未完成，请稍后重试。"
                result.queried > 0 && result.unsupported > 0 -> "部分目录不支持此分类。"
                else -> "可以试试其他分类或搜索作品名。"
            },
            action = "重试".takeIf { result.failed > 0 },
            onAction = onRetry,
        )
        else -> LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(result.works, key = { work ->
                val entry = work.representative
                "${entry.sourceId}:${entry.manga.id}:${entry.manga.url}"
            }) { work ->
                val manga = work.representative.manga
                ManyuBookCard(
                    manga.title,
                    work.coverVariant.manga.asMangaCover(),
                    null,
                    Modifier.width(108.dp),
                ) { onClickItem(manga) }
            }
        }
    }
    if (!result.loading && result.works.isNotEmpty() && result.unsupported > 0) {
        Text("部分目录不支持此分类", Modifier.padding(horizontal = 20.dp))
    }
    if (!result.loading && result.works.isNotEmpty() && result.failed > 0) {
        TextButton(onClick = onRetry, Modifier.padding(horizontal = 20.dp)) { Text("部分请求失败，重试") }
    }
}

@Composable
internal fun GlobalSearchContent(
    items: Map<Source, SearchItemResult>,
    contentPadding: PaddingValues,
    getManga: @Composable (Manga) -> State<Manga>,
    onClickSource: (Source) -> Unit,
    onClickItem: (Manga) -> Unit,
    onLongClickItem: (Manga) -> Unit,
    fromSourceId: Long? = null,
) {
    LazyColumn(
        contentPadding = contentPadding,
    ) {
        if (items.isEmpty()) item {
            ManyuEmptyState("暂无可显示的搜索结果", "检查已启用的来源与筛选条件，或换一个作品名重试。")
        }
        items.forEach { (source, result) ->
            item(key = source.id) {
                GlobalSearchResultItem(
                    title = fromSourceId?.let {
                        "▶ ${source.name}".takeIf { source.id == fromSourceId }
                    } ?: source.name,
                    subtitle = LocaleHelper.getLocalizedDisplayName(source.lang),
                    onClick = { onClickSource(source) },
                    modifier = Modifier.animateItem(),
                ) {
                    when (result) {
                        SearchItemResult.Loading -> {
                            GlobalSearchLoadingResultItem()
                        }
                        is SearchItemResult.Success -> {
                            GlobalSearchCardRow(
                                titles = result.result,
                                getManga = getManga,
                                onClick = onClickItem,
                                onLongClick = onLongClickItem,
                            )
                        }
                        is SearchItemResult.Error -> {
                            GlobalSearchErrorResultItem(message = result.throwable.message, onRetry = { onClickSource(source) })
                        }
                    }
                }
            }
        }
    }
}
