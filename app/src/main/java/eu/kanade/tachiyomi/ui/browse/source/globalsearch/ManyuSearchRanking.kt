package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.work.ManyuWork
import eu.kanade.tachiyomi.ui.work.WorkVariant
import eu.kanade.tachiyomi.ui.work.chapterCountKey
import eu.kanade.tachiyomi.ui.work.groupWorks
import eu.kanade.tachiyomi.ui.work.hasHanTitle
import eu.kanade.tachiyomi.ui.work.isChinese
import eu.kanade.tachiyomi.ui.work.readingPriority
import eu.kanade.tachiyomi.ui.work.isOrderedSubsequence
import eu.kanade.tachiyomi.ui.work.matchSpan
import eu.kanade.tachiyomi.ui.work.normalizedTitleWords
import eu.kanade.tachiyomi.ui.work.titleKey
import eu.kanade.tachiyomi.ui.work.rankingAliases
import tachiyomi.domain.manga.model.Manga

internal data class ManyuSearchHit(val source: Source, val manga: Manga) {
    fun asVariant() = WorkVariant(source.id, source.name, source.lang, manga)
}

internal data class SearchWork(val work: ManyuWork, val relevance: Int)

internal fun rankSearchWorks(query: String, variants: List<WorkVariant>, aliases: List<String> = emptyList()): List<SearchWork> {
    if (variants.isEmpty()) return emptyList()
    val exact = (aliases + query).mapTo(hashSetOf(), ::titleKey)
    val queryWords = normalizedTitleWords(query)
    val normalized = queryWords.replace(" ", "")
    val preparedAliases = (rankingAliases(query) + aliases.map(::normalizedTitleWords))
        .filter(String::isNotBlank)
        .distinct()
        .map(::prepareTerm)
    val preparedTerms = queryWords.split(' ').filter { it.isNotEmpty() }.map(::prepareTerm)
    // The ordered-subsequence rule is for unspaced CJK queries only: applied to Latin it makes
    // "man" match "Batman" (m-a-n in order) and drags unrelated titles into 相关作品.
    val subsequenceQuery = normalized.any { it.code >= 128 }
    // A Chinese query must not treat a Latin/Hangul alias as an exact title match:
    // "一人之下" and "The Outcast" are the same work, not the same edition.
    val hanQuery = query.hasHanTitle()
    fun relevance(title: String, words: String, key: String): Int {
        return when {
            normalized.isEmpty() -> 4
            key in exact || titleKey(title) in exact -> if (hanQuery && !title.hasHanTitle()) 1 else 0
            preparedAliases.any { startsWithWord(words, it.words) } -> 1
            preparedAliases.any { containsTerm(it, words, key) } -> 2
            preparedTerms.isNotEmpty() && preparedTerms.all { containsTerm(it, words, key) } -> 3
            // CJK 查询没有空格，"转生成史莱姆" 无法整体命中 "关于我转生后成为史莱姆的那件事"；
            // 允许字符按序出现（中间可夹字），否则这类查询会整批掉进"其他结果"。
            normalized.length >= 3 && subsequenceQuery && isOrderedSubsequence(normalized, key) -> 3
            else -> 4
        }
    }

    // Score once per title: the comparator used to re-normalise on every comparison.
    data class Scored(
        val variant: WorkVariant,
        val relevance: Int,
        val key: String,
        val span: Int,
    )
    val queryKey = normalized
    val chineseQuery = hanQuery
    val relevanceByVariant = HashMap<Triple<Long, String, Long>, Int>(variants.size)
    val scored = variants.map {
        val words = normalizedTitleWords(it.manga.title)
        val compact = words.replace(" ", "")
        val rel = relevance(it.manga.title, words, compact)
        relevanceByVariant[it.key] = rel
        Scored(
            it,
            rel,
            compact,
            if (rel == 3) matchSpan(queryKey, compact) else 0,
        )
    }
    val sorted = scored.sortedWith(
        compareBy<Scored>(
            { it.relevance },
            { it.span },
            { if (chineseQuery) it.variant.readingPriority() else 0 },
            { chineseQuery && it.key != queryKey },
            { chineseQuery && !it.variant.manga.title.hasHanTitle() },
            { it.key },
            { it.variant.sourceId },
            { it.variant.manga.url },
            { it.variant.manga.id },
        ),
    ).map { it.variant }
    return groupWorks(sorted, exact)
        .map { work ->
            val rep = work.representative
            val rel = relevanceByVariant[rep.key] ?: run {
                val words = normalizedTitleWords(rep.manga.title)
                relevance(rep.manga.title, words, words.replace(" ", ""))
            }
            SearchWork(work, rel)
        }
        .sortedBy { it.relevance }
}

/** A missing entry means unknown, even if other editions of this work returned zero. */
internal fun SearchWork.catalogCount(counts: Map<String, Int>): Int? {
    val known = work.variants.mapNotNull { counts[it.chapterCountKey] }
    return known.maxOrNull()?.takeIf { it > 0 || known.size == work.variants.size }
}

// An empty or unchecked Chinese edition cannot promote an English-only result.
private fun SearchWork.availablePriority(counts: Map<String, Int>): Int? = work.variants
    .filter { (counts[it.chapterCountKey] ?: 0) > 0 }.minOfOrNull { it.readingPriority() }

internal fun orderWorksByChapters(works: List<SearchWork>, counts: Map<String, Int>): List<SearchWork> {
    if (counts.isEmpty()) return works
    return works.map { it to it.catalogCount(counts) }
        .filterNot { it.second == 0 }
        .sortedWith(
            compareBy<Pair<SearchWork, Int?>> { it.first.relevance }
                .thenBy { it.first.availablePriority(counts) ?: Int.MAX_VALUE }
                .thenByDescending { it.second },
        )
        .map { it.first }
}

private fun ManyuWork.hasConfirmedChineseEdition(counts: Map<String, Int>): Boolean =
    variants.any { it.isChinese() && (counts[it.chapterCountKey] ?: 0) > 0 }

internal data class CatalogRows(
    val best: List<ManyuWork>,
    val related: List<ManyuWork>,
    val pending: List<ManyuWork>,
    val other: List<ManyuWork>,
)

internal fun catalogRows(
    works: List<SearchWork>,
    counts: Map<String, Int>,
    chineseQuery: Boolean = false,
): CatalogRows {
    val ordered = orderWorksByChapters(works, counts)
    val (relevant, other) = ordered.partition { it.relevance <= 3 }
    val (available, pending) = relevant.partition { it.catalogCount(counts) != null }
    // "最符合" for a Chinese query must be a Chinese edition with confirmed chapters;
    // an English release of the same work belongs under 相关作品.
    val (best, related) = available.partition {
        it.relevance == 0 && (!chineseQuery || it.work.hasConfirmedChineseEdition(counts))
    }
    return CatalogRows(best.map { it.work }, related.map { it.work }, pending.map { it.work }, other.map { it.work })
}

// Check one edition per card before spending the rest of the budget on alternatives.
// Reserve slots for late arrivals without stalling while a slow source finishes.
// Apply a per-title quota so unmerged duplicate cards of one popular title do not starve other works.
internal fun chapterProbeTargets(
    hits: List<SearchWork>,
    attempted: Set<String>,
    counts: Map<String, Int>,
    settled: Boolean,
): List<WorkVariant> {
    val emptyCount = counts.values.count { it == 0 }
    val limit = if (settled) {
        12 + emptyCount.coerceAtMost(6)
    } else {
        6 + emptyCount.coerceAtMost(4)
    }
    if (attempted.size >= limit) return emptyList()
    val remaining = limit - attempted.size

    val relevantHits = hits.filter { it.relevance <= 3 }.sortedBy { it.relevance }
    val candidatesPerHit = relevantHits.map { hit ->
        // A faster foreign catalog must not suppress a later Chinese edition.
        val best = hit.availablePriority(counts) ?: Int.MAX_VALUE
        hit to hit.work.variants
            .filter { it.readingPriority() < best && it.chapterCountKey !in counts }
            .sortedBy { it.readingPriority() }
    }

    val confirmedByTitle = hashMapOf<String, Int>()
    val activeByTitle = hashMapOf<String, Int>()
    for (hit in relevantHits) {
        val tKey = titleKey(hit.work.representative.manga.title)
        if (tKey.isEmpty()) continue
        val count = hit.catalogCount(counts)
        if (count != null && count > 0) {
            confirmedByTitle[tKey] = (confirmedByTitle[tKey] ?: 0) + 1
        } else if (hit.work.variants.any { it.chapterCountKey in attempted && counts[it.chapterCountKey] != 0 }) {
            activeByTitle[tKey] = (activeByTitle[tKey] ?: 0) + 1
        }
    }

    val prioritized = ArrayList<WorkVariant>(remaining)
    val overflow = ArrayList<WorkVariant>()
    val seen = HashSet<String>(attempted)

    for (index in 0..2) {
        for ((hit, variants) in candidatesPerHit) {
            val variant = variants.getOrNull(index) ?: continue
            val key = variant.chapterCountKey
            if (key in seen || key in counts) continue
            val tKey = titleKey(hit.work.representative.manga.title)
            val confirmed = confirmedByTitle[tKey] ?: 0
            val active = activeByTitle[tKey] ?: 0
            if (tKey.isNotEmpty() && (confirmed >= 2 || confirmed + active >= 3)) {
                overflow.add(variant)
            } else {
                seen.add(key)
                if (tKey.isNotEmpty()) activeByTitle[tKey] = active + 1
                prioritized.add(variant)
                if (prioritized.size >= remaining) return prioritized
            }
        }
    }
    for (variant in overflow) {
        if (prioritized.size >= remaining) break
        if (seen.add(variant.chapterCountKey)) {
            prioritized.add(variant)
        }
    }
    return prioritized
}

private val termRegexCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

private data class PreparedTerm(
    val words: String,
    val compact: String,
    val hasNonAscii: Boolean,
)

private fun prepareTerm(term: String): PreparedTerm = PreparedTerm(
    words = term,
    compact = term.replace(" ", ""),
    hasNonAscii = term.any { it.code >= 128 },
)

/** Prefix match that stops at a word boundary, so "man" does not match "manager". */
private fun startsWithWord(words: String, alias: String): Boolean =
    words.startsWith(alias) && (words.length == alias.length || words[alias.length] == ' ' || alias.last().code >= 128)

/**
 * Latin terms must match a whole word: the old plain `in` check made "man" hit "Batman"
 * and pushed unrelated titles into 相关作品. CJK has no word separators, so it stays a
 * substring match on the compact title.
 */
private fun containsTerm(term: PreparedTerm, words: String, compact: String): Boolean {
    if (term.words.isBlank()) return true
    if (term.hasNonAscii) return term.compact in compact
    val regex = termRegexCache.getOrPut(term.words) {
        Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(term.words) + "(?![\\p{L}\\p{N}])")
    }
    return regex.containsMatchIn(words)
}

/** Skip redundant re-ranking when a source update only adds Loading, Error, or empty results. */
internal fun hasSameRankedInput(
    previous: Map<Source, SearchItemResult>,
    current: Map<Source, SearchItemResult>,
): Boolean {
    var prevNonEmpty = 0
    for ((source, item) in previous) {
        if (item is SearchItemResult.Success && !item.isEmpty) {
            prevNonEmpty++
            val cur = current[source] as? SearchItemResult.Success ?: return false
            if (cur.result !== item.result && cur.result != item.result) return false
        }
    }
    var curNonEmpty = 0
    for ((_, item) in current) {
        if (item is SearchItemResult.Success && !item.isEmpty) {
            curNonEmpty++
        }
    }
    return prevNonEmpty == curNonEmpty
}

internal fun rankSearchHits(query: String, hits: List<ManyuSearchHit>): List<List<ManyuSearchHit>> {
    val variants = hits.map(ManyuSearchHit::asVariant)
    val original = variants.zip(hits).associate { (variant, hit) -> variant.key to hit }
    return rankSearchWorks(query, variants).map { result -> result.work.variants.map { original.getValue(it.key) } }
}
