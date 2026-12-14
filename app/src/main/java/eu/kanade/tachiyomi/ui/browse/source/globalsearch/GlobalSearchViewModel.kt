package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.Source
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.source.service.SourceManager

@AssistedInject
class GlobalSearchViewModel(
    @Assisted initialQuery: String,
    @Assisted initialExtensionFilter: String?,
    sourcePreferences: SourcePreferences,
    sourceManager: SourceManager,
    extensionManager: ExtensionManager,
    networkToLocalManga: NetworkToLocalManga,
    getManga: GetManga,
    private val preferences: SourcePreferences,
    private val basePreferences: BasePreferences,
) : SearchViewModel(
    initialState = State(
        searchQuery = initialQuery,
        sourceFilter = SourceFilter.All,
        recentSearches = if (basePreferences.incognitoMode.get()) emptyList() else preferences.manyuSearchHistory.get().readHistory(),
    ),
    sourcePreferences = sourcePreferences,
    sourceManager = sourceManager,
    extensionManager = extensionManager,
    networkToLocalManga = networkToLocalManga,
    getManga = getManga,
    preferences = preferences,
    workSearch = true,
    allowMetadata = { !basePreferences.incognitoMode.get() && initialExtensionFilter == null },
) {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(initialQuery: String, initialExtensionFilter: String?): GlobalSearchViewModel
    }

    init {
        extensionFilter = initialExtensionFilter
        if (initialQuery.isNotBlank() || !initialExtensionFilter.isNullOrBlank()) {
            if (extensionFilter != null) {
                // we're going to use custom extension filter instead
                setSourceFilter(SourceFilter.All)
            }
            if (extensionFilter == null) submitSearch(initialQuery) else search()
        }
    }

    fun submitSearch(query: String) {
        val text = query.trim()
        if (text.isBlank()) return
        if (extensionFilter == null && !basePreferences.incognitoMode.get()) {
            val entry = text.lineSequence().joinToString(" ").take(160)
            val recent = (listOf(entry) + preferences.manyuSearchHistory.get().readHistory()
                .filterNot { it.equals(entry, ignoreCase = true) })
                .take(8)
            preferences.manyuSearchHistory.set(recent.joinToString("\n"))
            updateState { it.copy(recentSearches = recent) }
        }
        updateSearchQuery(text)
        search()
    }

    fun refreshSearchHistory() {
        val recent = if (basePreferences.incognitoMode.get()) emptyList() else preferences.manyuSearchHistory.get().readHistory()
        updateState { it.copy(recentSearches = recent) }
    }

    fun clearSearchHistory() {
        preferences.manyuSearchHistory.set("")
        updateState { it.copy(recentSearches = emptyList()) }
    }

    override suspend fun getEnabledSources(): List<Source> {
        return super.getEnabledSources()
            .filter { state.value.sourceFilter != SourceFilter.PinnedOnly || "${it.id}" in pinnedSources }
    }
}

private fun String.readHistory() = lineSequence().filter { it.isNotBlank() }.take(8).toList()
