package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.ui.work.WorkVariant
import eu.kanade.tachiyomi.ui.work.chapterCountKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tachiyomi.domain.chapter.service.ChapterRecognition
import java.util.Locale

/** Only whole, explicitly numbered main chapters count toward a contiguous run. */
internal data class CatalogSummary(
    val count: Int,
    val consecutive: Int,
    val opening: SChapter?,
    val uniqueStart: Boolean,
)

private val extra = Regex("番外|外[传傳伝]|特[典別别]|外篇|预告|預告|외전|번외|prologue|extra|bonus|special|side story|preview", RegexOption.IGNORE_CASE)

internal fun summarizeCatalog(title: String, chapters: List<SChapter>): CatalogSummary {
    val usable = chapters.filter { it.url.isNotBlank() }
    val numbered = usable.mapNotNull { ch ->
        if (extra.containsMatchIn(ch.name)) return@mapNotNull null
        val supplied = ch.chapter_number.toDouble().takeIf { it > 0 }
        val parsed = ChapterRecognition.parseChapterNumber(title, ch.name)
        if (supplied != null && parsed > 0 && parsed != supplied) return@mapNotNull null
        val number = supplied ?: parsed
        if (number < 1 || number > 100_000 || number % 1.0 != 0.0) null else number.toInt() to ch
    }.groupBy({ it.first }, { it.second })
    var run = 0
    while (numbered.containsKey(run + 1)) run++
    val opening = numbered[1]?.lastOrNull() ?: numbered.minByOrNull { it.key }?.value?.lastOrNull()
        ?: usable.lastOrNull()
    val unique = opening?.takeIf { target -> usable.count { it.url == target.url } == 1 }
    return CatalogSummary(
        // Count different episode numbers even when an extension repeats a generic name.
        count = maxOf(distinctChapterCount(usable.distinctBy { it.url }), numbered.size),
        consecutive = run,
        opening = unique,
        uniqueStart = unique != null && numbered[1]?.size == 1,
    )
}

/** Small, in-memory snapshots. A replaced extension must never inherit another instance's opening. */
internal object ManyuChapterCounts {
    private data class Entry(val source: Source, val summary: CatalogSummary, val created: Long)
    private val cache = linkedMapOf<String, Entry>()
    private val slots = Semaphore(4)
    private val locks = Array(32) { Mutex() }

    private const val POSITIVE_TTL_NS = 300_000_000_000L
    private const val EMPTY_TTL_NS = 60_000_000_000L

    @Synchronized
    fun known(variant: WorkVariant, source: Source? = null): CatalogSummary? {
        val entry = cache[variant.chapterCountKey] ?: return null
        if (source != null && source !== entry.source) return null
        val ttl = if (entry.summary.count > 0) POSITIVE_TTL_NS else EMPTY_TTL_NS
        if (System.nanoTime() - entry.created > ttl) return null
        return entry.summary
    }

    @Synchronized
    fun clearEmpty() {
        cache.entries.removeAll { it.value.summary.count == 0 }
    }

    @Synchronized
    private fun store(source: Source, variant: WorkVariant, summary: CatalogSummary) {
        cache.remove(variant.chapterCountKey)
        cache[variant.chapterCountKey] = Entry(source, summary, System.nanoTime())
        if (cache.size > 96) cache.remove(cache.keys.first())
    }

    suspend fun load(source: Source, variant: WorkVariant): Int? = try {
        withTimeoutOrNull(8_000L) {
            slots.withPermit { withContext(Dispatchers.IO) { catalog(source, variant)?.count } }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: tachiyomi.domain.chapter.model.NoChaptersException) {
        store(source, variant, CatalogSummary(count = 0, consecutive = 0, opening = null, uniqueStart = false))
        0
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

    suspend fun catalog(source: Source, variant: WorkVariant): CatalogSummary? {
        if (source.id != variant.sourceId || variant.manga.source != source.id) return null
        val lock = locks[variant.chapterCountKey.hashCode() and 31]
        return lock.withLock {
            known(variant, source)?.let { return@withLock it }
            val update = source.getMangaUpdate(
                manga = variant.manga.toSManga(),
                chapters = emptyList(),
                fetchDetails = false,
                fetchChapters = true,
            )
            if (update.manga.url != variant.manga.url) return@withLock null
            val summary = summarizeCatalog(variant.manga.title, update.chapters)
            store(source, variant, summary)
            summary
        }
    }
}

internal fun distinctChapterCount(chapters: List<SChapter>): Int {
    val named = chapters.map { it.name.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty).distinct()
    return named.size.takeIf { it > 0 } ?: chapters.size
}
