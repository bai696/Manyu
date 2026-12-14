package eu.kanade.tachiyomi.ui.work

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.chapter.model.applyFilters
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.ManyuChapterCounts
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.summarizeCatalog
import eu.kanade.tachiyomi.util.chapter.selectReadingChapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.model.History
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.io.Serializable
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
class SelectManyuSource(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val sourceManager: SourceManager,
    private val getHistory: GetHistory,
    private val chapterRepository: ChapterRepository,
    private val downloadManager: DownloadManager,
    private val sourcePreferences: SourcePreferences,
) {
    private val probeSlots = Semaphore(4)

    internal suspend fun select(
        work: ManyuWork,
        counts: Map<String, Int> = emptyMap(),
    ): ReadingSourceSelection<WorkVariant>? = withContext(Dispatchers.IO) {
        // Resolve stored progress independently of extension readiness.
        val candidates = try {
            withTimeoutOrNull(2_000L) {
                work.variants.map { variant ->
                    Candidate(
                        variant,
                        getHistory.await(variant.manga.id),
                        chapterRepository.getChapterByMangaId(variant.manga.id, applyScanlatorFilter = false),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@withContext null

        val protected = candidates.filter { it.hasProgress }.maxWithOrNull(compareBy { it.lastRead })
            ?: candidates.firstOrNull { it.variant.manga.favorite }
        // A known-empty directory cannot be the default for a fresh search. Do not
        // drop saved editions before resolving history, or transfer a resume position.
        val eligible = candidates.filter { counts[it.variant.chapterCountKey] != 0 }
            .sortedByDescending { (counts[it.variant.chapterCountKey] ?: 0) > 0 }
        val anchor = protected ?: eligible.firstOrNull() ?: return@withContext null
        if (work.possibleMatch) return@withContext ReadingSourceSelection(anchor.variant, verified = false)

        // Initial work selection is not a chapter migration. Once there is progress or a
        // favourite, only that edition can supply the requested chapter and resume page.
        val fresh = protected == null && work.canSelectInitialEdition()
        val ordered = if (fresh) {
            val ranked = eligible.sortedWith(
                compareBy<Candidate> { it.variant.readingPriority() }
                    .thenByDescending { (counts[it.variant.chapterCountKey] ?: 0) > 0 },
            )
            // Keep a confirmed fallback even if several unchecked candidates arrived late.
            val confirmed = ranked.firstOrNull { (counts[it.variant.chapterCountKey] ?: 0) > 0 }
            val contenders = (ranked.take(1) + listOfNotNull(confirmed) + ranked.drop(1)).distinct().take(3)
            // A tap can precede the background counts. Share their locks and deadline, and
            // never let a blocking extension prevent the user from opening the details.
            withTimeoutOrNull(1_500L) {
                kotlinx.coroutines.supervisorScope {
                    contenders.take(2).filter { it.chapters.isEmpty() }.map { candidate ->
                        async {
                            try {
                                val source = sourceManager.get(candidate.variant.sourceId) ?: return@async
                                if (isCurrent(source)) runWorkOpeningProbe(appScope, probeSlots) {
                                    ManyuChapterCounts.catalog(source, candidate.variant)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // No score. The opening probe decides availability.
                            } catch (_: LinkageError) {
                                // Incompatible extension.
                            }
                        }
                    }.forEach { it.await() }
                }
            }
            val scores = contenders.associateWith { candidate ->
                if (candidate.chapters.isEmpty()) {
                    ManyuChapterCounts.known(candidate.variant)
                } else {
                    summarizeCatalog(candidate.variant.manga.title, candidate.chapters.map { it.toSChapter() })
                }
            }
            contenders.sortedWith(
                compareByDescending<Candidate> { scores[it]?.uniqueStart == true }
                    .thenBy { it.variant.readingPriority() }
                    .thenByDescending { scores[it]?.consecutive ?: 0 }
                    .thenByDescending { scores[it]?.count ?: 0 },
            )
        } else {
            listOf(anchor)
        }

        var verifiedOpening: ReadingChapterKey? = null
        selectReadingSource(ordered, Candidate::lastRead, preferred = protected) { candidate ->
            val sourceId = candidate.variant.sourceId
            if (!candidate.work.matches(candidate.variant.manga)) return@selectReadingSource false
            val stored = if (candidate.chapters.isNotEmpty()) storedOpeningChapter(candidate) else null
            val source = sourceManager.get(sourceId) ?: return@selectReadingSource false
            if (!isCurrent(source)) return@selectReadingSource false

            val chapter = if (candidate.hasProgress || candidate.chapters.isNotEmpty()) {
                if (fresh) {
                    val summary = summarizeCatalog(candidate.variant.manga.title, candidate.chapters.map { it.toSChapter() })
                    if (!summary.uniqueStart || summary.opening?.url != stored?.url) return@selectReadingSource false
                }
                stored
            } else {
                runWorkOpeningProbe(appScope, probeSlots) {
                    val summary = ManyuChapterCounts.catalog(source, candidate.variant)
                    summary?.takeIf { !fresh || it.uniqueStart }?.opening
                }
            } ?: return@selectReadingSource false
            val key = candidate.chapterKey(chapter) ?: return@selectReadingSource false
            if (!isCurrent(source)) return@selectReadingSource false
            val downloaded = downloadManager.isChapterDownloadedOnDisk(
                chapter.name,
                chapter.scanlator,
                chapter.url,
                candidate.variant.manga.title,
                source,
            )
            if (!isCurrent(source)) return@selectReadingSource false
            val available = downloaded || runWorkOpeningProbe(appScope, probeSlots) {
                source is HttpSource && source.hasOpeningImage(chapter, checkBody = fresh)
            } == true
            if (!available || !isCurrent(source)) return@selectReadingSource false
            verifiedOpening = key
            true
        }?.let { selection ->
            ReadingSourceSelection(
                selection.candidate.variant,
                selection.verified,
                verifiedOpening.takeIf { selection.verified },
            )
        }
    }

    private suspend fun isCurrent(source: Source): Boolean =
        sourceManager.get(source.id) === source && source.id.toString() !in sourcePreferences.disabledSources.get()

    private suspend fun storedOpeningChapter(candidate: Candidate): SChapter? {
        val manga = candidate.variant.manga
        val stored = chapterRepository.getChapterByMangaId(manga.id, applyScanlatorFilter = true)
        if (stored.isEmpty()) return null
        val eligible = stored.applyFilters(manga, downloadManager)
            .sortedWith(getChapterSort(manga, sortDescending = false))
        if (candidate.hasProgress && eligible.none { it.read || it.lastPageRead > 0 || it.id == candidate.latestHistoryId }) {
            return null
        }
        val opening = selectReadingChapter(eligible, history = candidate.history) ?: return null
        return opening.takeIf {
            candidate.chapters.singleOrNull { chapter -> chapter.url == it.url }?.id == it.id
        }?.toSChapter()
    }

    private data class Candidate(
        val variant: WorkVariant,
        val history: List<History>,
        val chapters: List<Chapter>,
    ) {
        val work = ReadingWorkKey(variant.sourceId, variant.manga.url)
        val latestHistory = history.filter { it.readAt != null }.maxByOrNull { requireNotNull(it.readAt) }
        val lastRead = latestHistory?.readAt
        val latestHistoryId = latestHistory?.chapterId
        val hasProgress = latestHistory != null || chapters.any { it.read || it.lastPageRead > 0 }

        fun chapterKey(chapter: SChapter): ReadingChapterKey? =
            chapter.url.takeIf { it.isNotBlank() }?.let { ReadingChapterKey(work, it) }
    }
}

private suspend fun HttpSource.hasOpeningImage(chapter: SChapter, checkBody: Boolean): Boolean {
    val pages = getPageList(chapter)
    if (pages.isEmpty()) return false
    // Some first images are banners. Check a second page only for automatic selection
    // between confirmed editions, inside the same deadline as the first image.
    for (page in pages.take(if (checkBody) 2 else 1)) {
        if (page.imageUrl.isNullOrEmpty()) page.imageUrl = getImageUrl(page)
        val valid = getImage(page).use { response ->
            response.isSuccessful && ImageUtil.findImageType { response.peekBody(32).byteStream() } != null
        }
        if (!valid) return false
    }
    return true
}

// An extension may block its own thread. Keep the caller's timeout independent of that thread
// and hold the slot until the worker really exits, even after requesting cancellation.
internal suspend fun <T> runWorkOpeningProbe(
    scope: CoroutineScope,
    slots: Semaphore,
    probe: suspend () -> T,
): T? {
    if (!slots.tryAcquire()) return null
    // Handle recoverable failures inside the worker. If an extension throws before
    // await(), a non-supervisor parent would otherwise cancel the whole fallback chain.
    val worker = scope.async(Dispatchers.IO) {
        try {
            probe()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }
    worker.invokeOnCompletion { slots.release() }
    return try {
        worker.await()
    } finally {
        worker.cancel()
    }
}

data class ReadingWorkKey(val sourceId: Long, val mangaUrl: String) : Serializable {
    internal fun matches(manga: Manga): Boolean =
        sourceId == manga.source && mangaUrl.isNotBlank() && mangaUrl == manga.url
}

data class ReadingChapterKey(val work: ReadingWorkKey, val chapterUrl: String) : Serializable {
    internal fun resolve(manga: Manga, chapters: List<Chapter>): Chapter? =
        if (chapterUrl.isNotBlank() && work.matches(manga)) {
            chapters.singleOrNull { it.mangaId == manga.id && it.url == chapterUrl }
        } else {
            null
        }
}
internal data class ReviewedOpening(val from: ReadingChapterKey, val to: ReadingChapterKey)

// Add only documented, reviewed equivalences for both the exact work edition and chapter.
private val reviewedOpenings = emptySet<ReviewedOpening>()

internal fun reviewedReaderAlternate(
    from: ReadingChapterKey,
    reviewed: Set<ReviewedOpening> = reviewedOpenings,
): ReadingChapterKey? = reviewed.singleOrNull { it.from == from }?.to?.takeIf {
    it.work.sourceId != from.work.sourceId && it.work.mangaUrl.isNotBlank() && it.chapterUrl.isNotBlank()
}

internal fun isReviewedOpening(
    from: ReadingChapterKey?,
    to: ReadingChapterKey,
    reviewed: Set<ReviewedOpening>,
): Boolean = from != null && ReviewedOpening(from, to) in reviewed

internal data class ReadingSourceSelection<T>(
    val candidate: T,
    val verified: Boolean,
    val opening: ReadingChapterKey? = null,
)

internal suspend fun <T : Any> selectReadingSource(
    candidates: List<T>,
    lastRead: (T) -> Instant?,
    preferred: T? = null,
    hasPages: suspend (T) -> Boolean,
): ReadingSourceSelection<T>? {
    val ordered = preferred?.let(::listOf) ?: candidates.sortedByDescending(lastRead)
    val fallback = ordered.firstOrNull() ?: return null
    // Bound the time a work card can keep the user waiting across slow or dead sources.
    val verified = withTimeoutOrNull(12_000L) {
        ordered.firstOrNull { candidate ->
            withTimeoutOrNull(4_000L) {
                try {
                    hasPages(candidate)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                } catch (_: LinkageError) {
                    false
                }
            } == true
        }
    }
    return ReadingSourceSelection(verified ?: fallback, verified != null)
}
