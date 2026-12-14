package eu.kanade.tachiyomi.util.chapter

import eu.kanade.domain.chapter.model.applyFilters
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.ui.manga.ChapterList
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.history.model.History
import tachiyomi.domain.manga.model.Manga

internal fun List<Chapter>.firstReadingChapter(manga: Manga): Chapter? =
    minWithOrNull(getChapterSort(manga, sortDescending = false))

internal fun List<ChapterList.Item>.selectEligibleReadingChapter(
    manga: Manga,
    history: List<History>,
    downloadedFilter: TriState = manga.downloadedFilter,
): Chapter? = selectReadingChapter(
    applyFilters(manga, downloadedFilter)
        .map { it.chapter }
        .sortedWith(getChapterSort(manga, sortDescending = false))
        .toList(),
    history = history,
)

/** Chapters are supplied in the reader's forward order, independent of the displayed sort direction. */
internal fun selectReadingChapter(
    chapters: List<Chapter>,
    chapterId: Long? = null,
    history: List<History> = emptyList(),
): Chapter? {
    val chapterIds = chapters.mapTo(hashSetOf()) { it.id }
    val resumeId = chapterId?.takeIf { it in chapterIds } ?: history.asSequence()
        .filter { it.readAt != null && it.chapterId in chapterIds }
        .maxWithOrNull(compareBy<History>({ it.readAt }, { it.id }))?.chapterId
    val index = chapters.indexOfFirst { it.id == resumeId }
    if (index >= 0) {
        val recorded = chapters[index]
        if (!recorded.read) return recorded
        return chapters.subList(index + 1, chapters.size).firstOrNull { !it.read } ?: recorded
    }
    return chapters.firstOrNull { !it.read && it.lastPageRead > 0 }
        ?: if (history.any { it.readAt != null }) null else selectFirstReadingChapter(chapters)
}

private fun selectFirstReadingChapter(chapters: List<Chapter>): Chapter? =
    chapters.firstOrNull { !it.read && it.chapterNumber > 0 && it.chapterNumber % 1 == 0.0 }
        ?: chapters.firstOrNull { !it.read }
        ?: chapters.firstOrNull()
