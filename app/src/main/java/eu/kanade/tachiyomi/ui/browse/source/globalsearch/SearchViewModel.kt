package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.produceState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.work.hasHanTitle
import eu.kanade.tachiyomi.ui.work.hasJapaneseKana
import eu.kanade.tachiyomi.ui.work.hasKoreanHangul
import eu.kanade.tachiyomi.ui.work.isChineseLanguageTag
import eu.kanade.tachiyomi.ui.work.languagePriority
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import mihon.domain.manga.model.toDomainManga
import tachiyomi.core.common.preference.toggle
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal

abstract class SearchViewModel(
    initialState: State = State(),
    private val sourcePreferences: SourcePreferences,
    private val sourceManager: SourceManager,
    private val extensionManager: ExtensionManager,
    private val networkToLocalManga: NetworkToLocalManga,
    private val getManga: GetManga,
    private val preferences: SourcePreferences,
    private val workSearch: Boolean = false,
    private val allowMetadata: () -> Boolean = { false },
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow<State>(initialState)

    // Subclasses can't touch the backing field (Kotlin forbids a visibility modifier on one),
    // so state writes from them go through here.
    protected fun updateState(function: (State) -> State) {
        state.update(function)
    }

    private val permits = Semaphore(5)
    private data class SearchCacheKey(val source: Source, val query: String, val aliases: List<String>)
    private data class CachedSearch(val result: SearchItemResult.Success, val loadedAt: Long)
    private val cache = LinkedHashMap<SearchCacheKey, CachedSearch>()
    private var searchJob: Job? = null

    private val enabledLanguages get() = sourcePreferences.enabledLanguages.get()
    private val disabledSources get() = sourcePreferences.disabledSources.get()
    protected val pinnedSources get() = sourcePreferences.pinnedSources.get()

    private var lastQuery: String? = null
    private var lastSourceFilter: SourceFilter? = null

    protected var extensionFilter: String? = null

    open val sortComparator = { map: Map<Source, SearchItemResult> ->
        compareBy<Source>(
            { (map[it] as? SearchItemResult.Success)?.isEmpty ?: true },
            { "${it.id}" !in pinnedSources },
            { "${it.name.lowercase()} (${it.lang})" },
            { it.id },
        )
    }

    init {
        viewModelScope.launch {
            preferences.globalSearchFilterState.changes().collectLatest { onlyShowHasResults ->
                state.update { it.copy(onlyShowHasResults = onlyShowHasResults) }
            }
        }
    }

    @Composable
    fun getManga(initialManga: Manga): androidx.compose.runtime.State<Manga> {
        return produceState(initialValue = initialManga) {
            getManga.subscribe(initialManga.url, initialManga.source)
                .filterNotNull()
                .collectLatest { manga ->
                    value = manga
                }
        }
    }

    open suspend fun getEnabledSources(): List<Source> {
        return sourceManager.getAll()
            .filter { (it.lang in enabledLanguages || it.isLocal()) && "${it.id}" !in disabledSources }
            .sortedWith(
                compareBy(
                    { "${it.id}" !in pinnedSources },
                    { "${it.name.lowercase()} (${it.lang})" },
                ),
            )
    }

    private suspend fun getSelectedSources(): List<Source> {
        val enabledSources = getEnabledSources()

        val filter = extensionFilter
        if (filter.isNullOrEmpty()) {
            return enabledSources
        }

        return extensionManager.getLoadedExtensions()
            .filter { it.pkgName == filter }
            .flatMap { it.sources }
            .filter { it in enabledSources }
    }

    fun updateSearchQuery(query: String?) {
        if (state.value.searchQuery == query) return
        state.update { it.copy(searchQuery = query) }
        if (workSearch && query.isNullOrBlank()) {
            searchJob?.cancel()
            lastQuery = null
            updateItems(
                items = emptyMap(),
                query = "",
                preparingSearch = false,
                missingChineseSources = false,
                includeAllSources = false,
                availableAllSources = 0,
            )
        }
    }

    fun setSourceFilter(filter: SourceFilter) {
        state.update { it.copy(sourceFilter = filter) }
        search()
    }

    fun toggleFilterResults() {
        preferences.globalSearchFilterState.toggle()
    }

    fun search() = startSearch(debounce = false)

    fun expandSearchToAllSources() {
        if (!workSearch || extensionFilter != null) return
        val current = state.value
        val query = current.submittedQuery.trim()
        if (current.preparingSearch || query.isBlank() || !query.hasHanTitle() ||
            current.includeAllSources || current.availableAllSources <= 0
        ) {
            return
        }
        if (current.searchQuery?.trim() != query) {
            state.update { it.copy(searchQuery = query) }
        }
        startSearch(debounce = false, expandToAll = true, queryOverride = query)
    }

    private fun startSearch(
        debounce: Boolean,
        expandToAll: Boolean = false,
        queryOverride: String? = null,
    ) {
        val query = (queryOverride ?: state.value.searchQuery)?.trim().orEmpty()
        val sourceFilter = state.value.sourceFilter
        if (query.isBlank()) return

        val sameQuery = lastQuery == query
        if (!workSearch && sameQuery && lastSourceFilter == sourceFilter) return
        val includeAll = resolveIncludeAllForSearch(
            query = query,
            sameQuery = sameQuery,
            currentIncludeAll = state.value.includeAllSources,
            expandToAll = expandToAll,
            workSearch = workSearch,
            extensionFilter = extensionFilter,
        )
        val preserveExisting = workSearch && sameQuery && expandToAll
        lastQuery = query
        lastSourceFilter = sourceFilter
        searchJob?.cancel()
        if (workSearch) {
            if (!sameQuery) {
                updateItems(
                    items = emptyMap(),
                    query = query,
                    preparingSearch = true,
                    missingChineseSources = false,
                    includeAllSources = false,
                    availableAllSources = 0,
                )
            } else {
                state.update {
                    it.copy(
                        preparingSearch = true,
                        missingChineseSources = if (preserveExisting) it.missingChineseSources else false,
                    )
                }
            }
        }

        searchJob = viewModelScope.launch {
            if (debounce) delay(400)
            val recheck = workSearch && !debounce && sameQuery && !expandToAll
            if (recheck) {
                ManyuChapterCounts.clearEmpty()
            }
            val now = SystemClock.elapsedRealtime()
            val (sources, missingChinese, availableAll) = try {
                withContext(Dispatchers.IO) {
                    val enabled = getSelectedSources()
                    val availableAllCount = countEnabledAllSources(query, enabled, workSearch, extensionFilter)
                    if (workSearch && extensionFilter == null) {
                        val filtered = filterSourcesForQuery(query, enabled, includeAllForHan = includeAll)
                        val missingZh = query.hasHanTitle() &&
                            enabled.any { !it.isLocal() } &&
                            filtered.none { !it.isLocal() }
                        val ordered = orderSourcesForSearch(
                            sources = filtered,
                            query = query,
                            pinnedSources = pinnedSources,
                            health = globalSourceSearchHealth,
                            nowMs = now,
                        )
                        Triple(ordered, missingZh, availableAllCount)
                    } else {
                        Triple(enabled, false, 0)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (preserveExisting) {
                    state.update { it.copy(preparingSearch = false) }
                } else {
                    updateItems(
                        items = emptyMap(),
                        query = query,
                        missingChineseSources = false,
                        includeAllSources = false,
                        availableAllSources = 0,
                    )
                }
                return@launch
            }
            val names = if (workSearch && extensionFilter == null && sources.isNotEmpty()) {
                if (query.hasHanTitle()) {
                    // Chinese search uses local Simplified/Traditional & Chinese aliases only:
                    // never blocks on AniList or translates into foreign languages.
                    SearchMetadata.resolveChineseOnly(query)
                } else {
                    withContext(Dispatchers.IO) {
                        SearchMetadata.resolve(query, !debounce && allowMetadata() && sources.any { !it.isLocal() })
                    }
                }
            } else {
                emptyList()
            }
            val onlineCount = sources.count { !it.isLocal() }
            val budget = SearchBudget(searchExtraBudget(query.length, onlineCount))
            val items = buildInitialSearchItems(
                sources = sources,
                existing = state.value.items,
                sameQuery = sameQuery,
                workSearch = workSearch,
                preserveExisting = preserveExisting,
            ) { source ->
                cache[SearchCacheKey(source, query, names)]?.takeIf {
                    canReuseSearch(now - it.loadedAt, it.result.isEmpty, debounce)
                }?.result
            }
            updateItems(
                items = items,
                query = query,
                aliases = names,
                recheck = recheck,
                missingChineseSources = missingChinese,
                includeAllSources = includeAll,
                availableAllSources = availableAll,
            )
            supervisorScope {
                // Build the queue from the health- and language-prioritized list, not the UI's sorted map.
                sources.filter { items[it] == SearchItemResult.Loading }.map { source ->
                    async {
                        val result = fetchSearchResult(source, query, names, budget)
                        if (workSearch && result is SearchItemResult.Success && !result.incomplete) {
                            val key = SearchCacheKey(source, query, names)
                            cache.remove(key)
                            cache[key] = CachedSearch(result, SystemClock.elapsedRealtime())
                            if (cache.size > 96) cache.remove(cache.keys.first())
                        }
                        updateItem(source, result)
                    }
                }.awaitAll()
            }
        }
    }

    private suspend fun fetchSearchResult(
        source: Source,
        query: String,
        names: List<String>,
        budget: SearchBudget,
    ): SearchItemResult = permits.withPermit {
        val startedAt = SystemClock.elapsedRealtime()
        try {
            withContext(Dispatchers.IO) {
                if (!workSearch) {
                    val page = source.getSearchManga(1, query, source.getFilterList())
                    val distinct = page.mangas.distinctBy { it.url }.map { it.toDomainManga(source.id) }
                    return@withContext SearchItemResult.Success(networkToLocalManga(distinct))
                }
                val expand = !source.isLocal() && extensionFilter == null
                val primary = if (expand) preferredQuery(query, source.lang, names) else query
                val fallback = if (expand) fallbackQuery(query, primary, source.lang, names) else query
                val preferHan = expand && languagePriority(source.lang) <= 2 && primary.hasHanTitle()
                val hits = collectSearchPages(query, primary, names, budget, fallback, preferHan) { text, page ->
                    source.getSearchManga(page, text, source.getFilterList())
                }
                val finishedAt = SystemClock.elapsedRealtime()
                if (hits.incomplete && hits.titles.isEmpty()) {
                    if (!source.isLocal()) globalSourceSearchHealth.recordFailure(source.id, finishedAt)
                    SearchItemResult.Error(IllegalStateException("搜索未完成"))
                } else {
                    if (!source.isLocal()) {
                        if (hits.incomplete) {
                            globalSourceSearchHealth.recordFailure(source.id, finishedAt)
                        } else {
                            globalSourceSearchHealth.recordSuccess(source.id, finishedAt - startedAt, finishedAt)
                        }
                    }
                    val localManga = if (hits.titles.isEmpty()) {
                        emptyList()
                    } else {
                        networkToLocalManga(hits.titles.map { it.toDomainManga(source.id) })
                    }
                    SearchItemResult.Success(
                        localManga,
                        incomplete = hits.incomplete,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!source.isLocal()) globalSourceSearchHealth.recordFailure(source.id, SystemClock.elapsedRealtime())
            SearchItemResult.Error(e)
        } catch (e: LinkageError) {
            if (!source.isLocal()) globalSourceSearchHealth.recordFailure(source.id, SystemClock.elapsedRealtime())
            SearchItemResult.Error(e)
        }
    }

    private fun updateItems(
        items: Map<Source, SearchItemResult>,
        query: String,
        preparingSearch: Boolean = false,
        aliases: List<String> = emptyList(),
        recheck: Boolean = false,
        missingChineseSources: Boolean = false,
        includeAllSources: Boolean = false,
        availableAllSources: Int = 0,
    ) {
        state.update {
            it.copy(
                submittedQuery = query,
                checkRound = if (recheck) it.checkRound + 1 else it.checkRound,
                searchAliases = aliases,
                preparingSearch = preparingSearch,
                missingChineseSources = missingChineseSources,
                includeAllSources = includeAllSources,
                availableAllSources = availableAllSources,
                items = items
                    .toSortedMap(sortComparator(items)),
            )
        }
    }

    private fun updateItem(source: Source, result: SearchItemResult) {
        state.update { currentState ->
            val newItems = currentState.items + (source to result)
            currentState.copy(
                items = newItems.toSortedMap(sortComparator(newItems)),
            )
        }
    }

    fun setMigrateDialog(currentId: Long, target: Manga) {
        viewModelScope.launch(Dispatchers.IO) {
            val current = getManga.await(currentId) ?: return@launch
            state.update { it.copy(dialog = Dialog.Migrate(target, current)) }
        }
    }

    fun clearDialog() {
        state.update { it.copy(dialog = null) }
    }

    @Immutable
    data class State(
        val from: Manga? = null,
        val searchQuery: String? = null,
        val submittedQuery: String = "",
        val checkRound: Int = 0,
        val searchAliases: List<String> = emptyList(),
        val sourceFilter: SourceFilter = SourceFilter.PinnedOnly,
        val onlyShowHasResults: Boolean = false,
        val items: Map<Source, SearchItemResult> = mapOf(),
        val dialog: Dialog? = null,
        val recentSearches: List<String> = emptyList(),
        val preparingSearch: Boolean = false,
        val missingChineseSources: Boolean = false,
        val includeAllSources: Boolean = false,
        val availableAllSources: Int = 0,
    ) {
        val progress: Int = items.count { it.value !is SearchItemResult.Loading }
        val total: Int = items.size
        val filteredItems = items.filter { (_, result) -> result.isVisible(onlyShowHasResults) }
        val canExpandToAllSources: Boolean
            get() = !includeAllSources && availableAllSources > 0 && submittedQuery.hasHanTitle()
    }

    sealed interface Dialog {
        data class Migrate(val target: Manga, val current: Manga) : Dialog
    }
}

// A deliberate resubmission can follow a login or a change in catalog availability.
internal fun canReuseSearch(ageMs: Long, empty: Boolean, debounce: Boolean): Boolean =
    ageMs in 0L until 120_000L && (!empty || debounce)

// Scale extra paging/fallback budget with enabled online sources so multi-source setups don't starve.
internal fun searchExtraBudget(queryLength: Int, onlineSources: Int): Int =
    if (queryLength <= 1) onlineSources.coerceIn(2, 4) else (onlineSources * 2).coerceIn(8, 24)

internal fun isAllLanguageTag(language: String): Boolean =
    language.trim().equals("all", ignoreCase = true)

internal fun countEnabledAllSources(
    query: String,
    enabledSources: List<Source>,
    workSearch: Boolean,
    extensionFilter: String?,
): Int = if (workSearch && extensionFilter == null && query.hasHanTitle()) {
    enabledSources.count { !it.isLocal() && isAllLanguageTag(it.lang) }
} else {
    0
}

internal fun resolveIncludeAllForSearch(
    query: String,
    sameQuery: Boolean,
    currentIncludeAll: Boolean,
    expandToAll: Boolean,
    workSearch: Boolean,
    extensionFilter: String?,
): Boolean = workSearch && extensionFilter == null && query.hasHanTitle() &&
    sameQuery && (expandToAll || currentIncludeAll)

internal fun buildInitialSearchItems(
    sources: List<Source>,
    existing: Map<Source, SearchItemResult>,
    sameQuery: Boolean,
    workSearch: Boolean,
    preserveExisting: Boolean,
    reusableCached: (Source) -> SearchItemResult.Success?,
): Map<Source, SearchItemResult> = sources.associateWith { source ->
    if (workSearch) {
        if (preserveExisting && sameQuery) {
            val previous = existing[source]
            if (previous != null && previous !is SearchItemResult.Loading) {
                return@associateWith previous
            }
        }
        reusableCached(source) ?: SearchItemResult.Loading
    } else {
        existing[source].takeIf { sameQuery } ?: SearchItemResult.Loading
    }
}

/**
 * Route enabled sources by the query script:
 * - Chinese (Han without Kana/Hangul): strictly Simplified/Traditional Chinese (`zh*`) + local by default,
 *   optionally adding enabled multi-language (`all`) sources when explicitly requested by the user.
 * - Japanese Kana: `ja*` + `all` + local (falling back to all sources only if none enabled).
 * - Korean Hangul: `ko*` + `all` + local (falling back to all sources only if none enabled).
 * - Other (e.g. Latin): all enabled sources.
 */
internal fun filterSourcesForQuery(
    query: String,
    sources: List<Source>,
    includeAllForHan: Boolean = false,
): List<Source> {
    if (sources.isEmpty()) return emptyList()
    return when {
        query.hasHanTitle() -> sources.filter {
            it.isLocal() || isChineseLanguageTag(it.lang) || (includeAllForHan && isAllLanguageTag(it.lang))
        }
        query.hasJapaneseKana() -> {
            val matched = sources.filter {
                it.isLocal() || isAllLanguageTag(it.lang) ||
                    it.lang.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_') == "ja"
            }
            if (matched.any { !it.isLocal() }) matched else sources
        }
        query.hasKoreanHangul() -> {
            val matched = sources.filter {
                it.isLocal() || isAllLanguageTag(it.lang) ||
                    it.lang.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_') == "ko"
            }
            if (matched.any { !it.isLocal() }) matched else sources
        }
        else -> sources
    }
}

internal fun orderSourcesForSearch(
    sources: List<Source>,
    query: String,
    pinnedSources: Set<String>,
    health: SourceSearchHealth,
    nowMs: Long,
): List<Source> {
    val chinese = query.hasHanTitle()
    return sources.sortedWith(
        compareBy<Source>(
            { !it.isLocal() },
            { health.healthTier(it.id, nowMs) },
            { "${it.id}" !in pinnedSources },
            { if (chinese) languagePriority(it.lang) else 0 },
            { health.latencyBucket(it.id) },
        ),
    )
}

/** Session-scoped health & latency tracker so slow or failing sources don't clog the search queue. */
internal class SourceSearchHealth {
    private data class Metrics(
        val consecutiveFailures: Int = 0,
        val lastFailureAt: Long = 0L,
        val emaLatencyMs: Long = DEFAULT_LATENCY_MS,
    )

    private val bySource = ConcurrentHashMap<Long, Metrics>()

    fun recordSuccess(sourceId: Long, elapsedMs: Long, nowMs: Long = 0L) {
        val clamped = elapsedMs.coerceIn(50L, 12_000L)
        bySource.compute(sourceId) { _, prev ->
            val ema = if (prev == null) clamped else (prev.emaLatencyMs * 3L + clamped) / 4L
            Metrics(consecutiveFailures = 0, lastFailureAt = 0L, emaLatencyMs = ema)
        }
    }

    fun recordFailure(sourceId: Long, nowMs: Long) {
        bySource.compute(sourceId) { _, prev ->
            val current = prev ?: Metrics()
            current.copy(
                consecutiveFailures = (current.consecutiveFailures + 1).coerceAtMost(10),
                lastFailureAt = nowMs,
            )
        }
    }

    fun healthTier(sourceId: Long, nowMs: Long): Int {
        val m = bySource[sourceId] ?: return 0
        if (m.consecutiveFailures <= 0) return 0
        val cooledDown = nowMs - m.lastFailureAt >= COOLDOWN_MS
        if (cooledDown) return 1
        return if (m.consecutiveFailures >= 2) 2 else 1
    }

    fun latencyBucket(sourceId: Long): Int {
        val ms = bySource[sourceId]?.emaLatencyMs ?: DEFAULT_LATENCY_MS
        return (ms / 500L).toInt()
    }

    companion object {
        private const val DEFAULT_LATENCY_MS = 1_500L
        private const val COOLDOWN_MS = 90_000L
    }
}

private val globalSourceSearchHealth = SourceSearchHealth()

enum class SourceFilter {
    All,
    PinnedOnly,
}

sealed interface SearchItemResult {
    data object Loading : SearchItemResult

    data class Error(
        val throwable: Throwable,
    ) : SearchItemResult

    data class Success(
        val result: List<Manga>,
        val incomplete: Boolean = false,
    ) : SearchItemResult {
        val isEmpty: Boolean
            get() = result.isEmpty()
    }

    fun isVisible(onlyShowHasResults: Boolean): Boolean {
        return !onlyShowHasResults || (this is Success && !this.isEmpty)
    }
}
