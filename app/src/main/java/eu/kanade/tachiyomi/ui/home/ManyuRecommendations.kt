package eu.kanade.tachiyomi.ui.home

import androidx.paging.PagingSource
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.work.ManyuWork
import eu.kanade.tachiyomi.ui.work.WorkVariant
import eu.kanade.tachiyomi.ui.work.groupWorks
import eu.kanade.tachiyomi.ui.work.isChinese
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import mihon.domain.manga.model.toDomainManga
import tachiyomi.data.source.NoResultsException
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.model.Source
import tachiyomi.domain.source.service.SourceManager

internal enum class CatalogueFeed(val query: String) {
    Popular(GetRemoteManga.QUERY_POPULAR),
    Latest(GetRemoteManga.QUERY_LATEST),
}

internal data class CataloguePage(val source: Source, val feed: CatalogueFeed, val books: List<Manga>)

internal data class ManyuCatalogue(
    val pages: List<CataloguePage> = emptyList(),
    val sourceCount: Int = 0,
    val loading: Boolean = false,
    val failures: Int = 0,
    val visibleCount: Int = 8,
    val canChangeBatch: Boolean = false,
)

internal data class RecommendationSection(val title: String, val works: List<ManyuWork>)

internal fun recommendationSections(pages: List<CataloguePage>): List<RecommendationSection> {
    val placements = pages.flatMap { page ->
        page.books.mapIndexed { index, manga ->
            Placement(WorkVariant(page.source.id, page.source.name, page.source.lang, manga), page.feed, index)
        }
    }
    val byVariant = placements.groupBy { it.variant.key }
    val works = catalogueWorks(pages)
    fun rank(work: ManyuWork, feed: CatalogueFeed): Int = work.variants
        .flatMap { byVariant[it.key].orEmpty() }
        .filter { it.feed == feed }
        .minOfOrNull { it.rank } ?: Int.MAX_VALUE

    fun forFeed(feed: CatalogueFeed, candidates: List<ManyuWork>) = candidates
        .filter { rank(it, feed) != Int.MAX_VALUE }
        .sortedWith(
            compareBy<ManyuWork>(
                { !(it.knownJapanese && it.representative.isChinese()) },
                { !it.representative.isChinese() },
                { rank(it, feed) },
                { -it.sourceCount },
                { it.representative.sourceId },
                { it.representative.manga.url },
            ),
        )

    val popular = forFeed(CatalogueFeed.Popular, works)
    val japanese = popular.filter { it.knownJapanese || ManyuCategory.Japanese.matches(it) }
    val chinese = popular.filter(ManyuCategory.Chinese::matches)
    val korean = popular.filter(ManyuCategory.Korean::matches)
    val completed = works.filter { work ->
        !work.possibleMatch && work.variants.any { it.manga.initialized } && ManyuCategory.Completed.matches(work)
    }
    return listOf(
        RecommendationSection("今日精选", popular - (japanese + chinese + korean).toSet()),
        RecommendationSection("热门日漫", japanese),
        RecommendationSection("近期更新", forFeed(CatalogueFeed.Latest, works)),
        RecommendationSection("完结佳作", completed),
        RecommendationSection("国漫精选", chinese),
        RecommendationSection("韩漫精选", korean),
    ).filter { it.works.isNotEmpty() }
}

internal fun catalogueWorks(pages: List<CataloguePage>): List<ManyuWork> = groupWorks(
    pages.flatMap { page ->
        page.books.mapIndexed { rank, manga ->
            Placement(WorkVariant(page.source.id, page.source.name, page.source.lang, manga), page.feed, rank)
        }
    }.sortedWith(compareBy({ !it.variant.isChinese() }, { it.rank }, { it.variant.sourceId }))
        .map { it.variant },
)

private data class Placement(val variant: WorkVariant, val feed: CatalogueFeed, val rank: Int)

/** Uses the same installed-extension paging path as source browsing. Null means a failed request. */
internal class ManyuCatalogueFetcher(
    private val getRemoteManga: GetRemoteManga,
    private val sourceManager: SourceManager,
) {
    private val permits = Semaphore(4)

    suspend fun fetch(source: Source, feed: CatalogueFeed): CataloguePage? = permits.withPermit {
        val books = try {
            withTimeoutOrNull(12_000) {
                when (val result = getRemoteManga(source.id, feed.query, FilterList()).load(
                    PagingSource.LoadParams.Refresh(key = null, loadSize = 24, placeholdersEnabled = false),
                )) {
                    is PagingSource.LoadResult.Page -> result.data.take(24)
                    is PagingSource.LoadResult.Error -> if (result.throwable is NoResultsException) emptyList() else null
                    is PagingSource.LoadResult.Invalid -> null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
        books?.let { CataloguePage(source, feed, enrich(source.id, it)) }
    }

    private suspend fun enrich(sourceId: Long, books: List<Manga>): List<Manga> {
        val source = sourceManager.get(sourceId) ?: return books
        return withContext(Dispatchers.IO) {
            books.take(3).map { manga ->
                if (manga.initialized) return@map manga
                try {
                    withTimeoutOrNull(2_500L) {
                        val details = source.getMangaUpdate(
                            manga.toSManga(),
                            emptyList(),
                            fetchDetails = true,
                            fetchChapters = false,
                        ).manga.toDomainManga(sourceId)
                        // Keep the persisted identity and flags. The detail screen owns persistence.
                        manga.copy(
                            author = details.author ?: manga.author,
                            artist = details.artist ?: manga.artist,
                            genre = details.genre ?: manga.genre,
                            initialized = details.initialized,
                            status = details.status.takeUnless { it == SManga.UNKNOWN.toLong() } ?: manga.status,
                        )
                    } ?: manga
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    manga
                } catch (_: LinkageError) {
                    manga
                }
            } + books.drop(3)
        }
    }
}
