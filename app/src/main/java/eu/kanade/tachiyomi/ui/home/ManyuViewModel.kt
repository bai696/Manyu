package eu.kanade.tachiyomi.ui.home

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.domain.chapter.model.applyFilters
import eu.kanade.domain.source.interactor.GetEnabledSources
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.util.chapter.selectReadingChapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal

/** UI adapter only: the upstream database, download manager and resume policy remain authoritative. */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class ManyuViewModel(
    getLibraryManga: GetLibraryManga,
    private val getHistory: GetHistory,
    getEnabledSources: GetEnabledSources,
    getRemoteManga: GetRemoteManga,
    sourceManager: SourceManager,
    private val getMangaWithChapters: GetMangaWithChapters,
    private val downloadManager: DownloadManager,
) : ViewModel() {
    val error = MutableStateFlow<String?>(null)
    val library = getLibraryManga.subscribe()
        .catch { error.value = "书架读取失败，请重新打开页面重试" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val history = getHistory.subscribe("")
        .catch { error.value = "阅读历史读取失败，请重新打开页面重试" }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private data class CatalogueRequest(val batch: Int = 0, val refresh: Int = 0)
    private data class CachedPage(val page: CataloguePage, val loadedAt: Long)

    private val catalogueRequest = MutableStateFlow(CatalogueRequest())
    private val visibleCount = MutableStateFlow(8)
    private val fetcher = ManyuCatalogueFetcher(getRemoteManga, sourceManager)
    private val categorySearch = ManyuCategorySearch(getEnabledSources, getRemoteManga, sourceManager)
    private val catalogueCache = LinkedHashMap<Pair<Long, CatalogueFeed>, CachedPage>()
    private var lastRefresh = 0

    @OptIn(ExperimentalCoroutinesApi::class)
    private val feeds = combine(
        getEnabledSources.subscribe()
            .map { list ->
                list.filterNot { it.isUsedLast || it.isStub || it.isLocal() }
                    .sortedWith(compareBy({ !it.lang.startsWith("zh", ignoreCase = true) }, { it.id }))
            }
            .distinctUntilChanged(),
        catalogueRequest,
        ::Pair,
    ).transformLatest { (sources, request) ->
        val batches = sources.chunked(6)
        val selected = if (batches.isEmpty()) emptyList() else batches[request.batch % batches.size]
        val tasks = selected.flatMap { source ->
            val feeds = if (source.supportsLatest) CatalogueFeed.entries else listOf(CatalogueFeed.Popular)
            feeds.map { source to it }
        }
        val force = lastRefresh != request.refresh
        lastRefresh = request.refresh
        val now = SystemClock.elapsedRealtime()
        val cached = tasks.mapNotNull { (source, feed) ->
            catalogueCache[source.id to feed]?.page?.copy(source = source)
        }
        val pending = tasks.filter { (source, feed) ->
            val entry = catalogueCache[source.id to feed]
            force || entry == null || now - entry.loadedAt >= 5 * 60_000L
        }
        var current = ManyuCatalogue(
            pages = cached,
            sourceCount = sources.size,
            loading = pending.isNotEmpty(),
            canChangeBatch = batches.size > 1,
        )
        emit(current)
        var remaining = pending.size
        channelFlow {
            supervisorScope {
                pending.forEach { (source, feed) ->
                    launch { send(fetcher.fetch(source, feed)) }
                }
            }
        }.collect { page ->
            remaining--
            if (page != null) {
                val key = page.source.id to page.feed
                catalogueCache.remove(key)
                catalogueCache[key] = CachedPage(page, SystemClock.elapsedRealtime())
                if (catalogueCache.size > 48) catalogueCache.remove(catalogueCache.keys.first())
                current = current.copy(
                    pages = current.pages.filterNot { it.source.id == page.source.id && it.feed == page.feed } + page,
                )
            } else {
                current = current.copy(failures = current.failures + 1)
            }
            current = current.copy(loading = remaining > 0)
            emit(current)
        }
    }.catch { emit(ManyuCatalogue(failures = 1)) }

    internal val catalogue = combine(feeds, visibleCount) { feed, count -> feed.copy(visibleCount = count) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ManyuCatalogue(loading = true))

    fun retryCatalogue() {
        catalogueRequest.update { it.copy(refresh = it.refresh + 1) }
    }

    fun changeCatalogueBatch() {
        visibleCount.value = 8
        catalogueRequest.update { it.copy(batch = it.batch + 1) }
    }

    fun showMoreCatalogue() {
        visibleCount.update { it + 8 }
    }

    internal fun browseCategory(category: ManyuCategory) = categorySearch.browse(category)

    suspend fun resume(mangaId: Long, chapterId: Long) = startOrResume(mangaId, chapterId)

    suspend fun startOrResume(mangaId: Long, chapterId: Long? = null): tachiyomi.domain.chapter.model.Chapter? {
        val manga = getMangaWithChapters.awaitManga(mangaId)
        val eligible = getMangaWithChapters.awaitChapters(mangaId, applyScanlatorFilter = true)
            .applyFilters(manga, downloadManager)
            .sortedWith(getChapterSort(manga, sortDescending = false))
        return selectReadingChapter(
            eligible,
            chapterId = chapterId,
            history = getHistory.await(mangaId),
        )
    }

    fun downloaded(manga: Manga): Boolean = downloadManager.getDownloadCount(manga) > 0
}
