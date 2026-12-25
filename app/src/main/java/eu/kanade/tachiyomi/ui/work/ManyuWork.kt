package eu.kanade.tachiyomi.ui.work

import com.ibm.icu.text.Transliterator
import tachiyomi.domain.manga.model.Manga
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal data class WorkVariant(val sourceId: Long, val sourceName: String, val language: String, val manga: Manga) {
    val key get() = Triple(sourceId, manga.url, manga.id)
}

internal data class ManyuWork(val variants: List<WorkVariant>, val possibleMatch: Boolean = false) {
    val representative get() = variants.first()
    fun cardTitle(counts: Map<String, Int>, preferChinese: Boolean = false): String {
        val available = variants.filter { (counts[it.chapterCountKey] ?: 0) > 0 }
        val candidates = available.ifEmpty { variants.filter { counts[it.chapterCountKey] != 0 } }
        val comparator = if (preferChinese) {
            compareBy<WorkVariant> { if (it.isChinese()) 0 else 1 }
                .thenBy { if (it.manga.title.hasHanTitle()) 0 else 1 }
                .thenBy { it.readingPriority() }
        } else {
            compareBy<WorkVariant> { it.readingPriority() }.thenBy { !it.manga.title.hasHanTitle() }
        }
        return candidates.minWithOrNull(comparator)?.manga?.title ?: representative.manga.title
    }

    val sourceCount get() = variants.map { it.sourceId }.distinct().size
    val knownJapanese get() = titleKey(representative.manga.title) in aliases

    /** One cover per work: clear thumbnail first, then the reading language, then stable input order. */
    val coverVariant get() = variants.withIndex().maxWithOrNull(
        compareBy<IndexedValue<WorkVariant>>(
            { if (it.value.manga.thumbnailUrl.isNullOrBlank()) 0 else 1 },
            { if (it.value.isChinese()) 1 else 0 },
            { -it.index },
        ),
    )?.value ?: representative
}

private val traditionalToSimplified = ThreadLocal.withInitial { Transliterator.getInstance("Traditional-Simplified") }
private val simplifiedToTraditional = ThreadLocal.withInitial { Transliterator.getInstance("Simplified-Traditional") }
// Fold katakana to hiragana so "ナルト" and "なると" compare equal.
private val katakanaToHiragana = ThreadLocal.withInitial { Transliterator.getInstance("Katakana-Hiragana") }
private val separators = Regex("[\\p{P}\\p{Z}\\s]+")

/** Drop accents on Latin letters only; Japanese dakuten/handakuten must survive. */
private fun foldLatinAccents(value: String): String {
    val decomposed = Normalizer.normalize(value, Normalizer.Form.NFD)
    val out = StringBuilder(decomposed.length)
    var latinBase = false
    for (ch in decomposed) {
        if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt() && latinBase) continue
        out.append(ch)
        latinBase = ch in 'a'..'z' || ch in 'A'..'Z'
    }
    return Normalizer.normalize(out, Normalizer.Form.NFC)
}
private val unknownCredits = setOf("", "unknown", "n a", "未知", "不详", "佚名", "anonymous")
private val normalizedWordsCache = ConcurrentHashMap<String, String>()
private const val NORMALIZED_CACHE_LIMIT = 2048

// Only strip leading/trailing bracketed catalog/format tags (never derivative markers like 外传/小说).
private val leadingBracketTag = Regex("^\\s*(?:\\[([^\\]]+)]|【([^】]+)】|\\(([^)]+)\\)|（([^）]+)）)\\s*")
private val trailingBracketTag = Regex("\\s*(?:\\[([^\\]]+)]|【([^】]+)】|\\(([^)]+)\\)|（([^）]+)）)\\s*$")
private val catalogNoiseTokens = setOf(
    "全彩", "彩漫", "彩色", "彩版", "彩页", "黑白",
    "连载", "连载中", "完结", "已完结", "全集", "全本", "最新",
    "国漫", "国产", "日漫", "韩漫", "港漫", "台漫", "美漫",
    "汉化", "官译", "官方", "官方版", "正版", "精校", "条漫", "竖屏",
    "生肉", "熟肉", "无修", "无删减", "未删减", "修正", "修正版", "高清",
    "中文", "中文版", "简体", "繁体", "简中", "繁中", "国语",
    "full", "color", "colored", "official", "uncensored", "raw", "chinese", "hd",
)

private fun isCatalogNoiseTag(rawTag: String): Boolean {
    val words = normalizedWords(rawTag)
    if (words.isEmpty()) return false
    if (words in catalogNoiseTokens) return true
    val parts = words.split(' ').filter { it.isNotEmpty() }
    if (parts.isNotEmpty() && parts.all { it in catalogNoiseTokens }) return true
    // Handle unspaced compound Chinese tags like "全彩无修" or "高清汉化".
    val compact = words.replace(" ", "")
    var pos = 0
    while (pos < compact.length) {
        val matched = catalogNoiseTokens.firstOrNull { token ->
            token.length >= 2 && compact.startsWith(token, pos)
        } ?: return false
        pos += matched.length
    }
    return pos == compact.length
}

internal fun stripCatalogTags(value: String): String {
    var current = value.trim()
    while (current.isNotEmpty()) {
        val lead = leadingBracketTag.find(current)
        if (lead != null) {
            val tag = lead.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            val remainder = current.substring(lead.range.last + 1).trim()
            if (remainder.isNotEmpty() && isCatalogNoiseTag(tag)) {
                current = remainder
                continue
            }
        }
        val trail = trailingBracketTag.find(current)
        if (trail != null) {
            val tag = trail.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
            val remainder = current.substring(0, trail.range.first).trim()
            if (remainder.isNotEmpty() && isCatalogNoiseTag(tag)) {
                current = remainder
                continue
            }
        }
        break
    }
    return current
}

internal fun normalizedWords(value: String): String {
    if (value.isEmpty()) return ""
    if (value.length <= 200) {
        normalizedWordsCache[value]?.let { return it }
    }
    val compat = Normalizer.normalize(value, Normalizer.Form.NFKC)
    val folded = requireNotNull(katakanaToHiragana.get()).transliterate(foldLatinAccents(compat))
    val result = requireNotNull(traditionalToSimplified.get()).transliterate(folded)
        .lowercase(Locale.ROOT).replace(separators, " ").trim()
    if (value.length <= 200) {
        if (normalizedWordsCache.size >= NORMALIZED_CACHE_LIMIT) {
            normalizedWordsCache.clear()
        }
        normalizedWordsCache[value] = result
    }
    return result
}

internal fun normalizedTitleWords(value: String): String = normalizedWords(stripCatalogTags(value))

internal fun normalizedTitle(value: String): String = normalizedTitleWords(value).replace(" ", "")

/** 字符按顺序出现即可（允许中间夹字）：让「转生成史莱姆」也能命中「关于我转生后成为史莱姆的那件事」。 */
internal fun isOrderedSubsequence(needle: String, haystack: String): Boolean {
    if (needle.isEmpty()) return true
    var i = 0
    for (ch in haystack) {
        if (ch == needle[i]) {
            i++
            if (i == needle.length) return true
        }
    }
    return false
}

/** 子序列匹配的跨度：越短越像同一个标题，用于同分排序。未命中回传 Int.MAX_VALUE。 */
internal fun matchSpan(needle: String, haystack: String): Int {
    if (needle.isEmpty()) return 0
    var best = Int.MAX_VALUE
    for (start in haystack.indices) {
        if (haystack[start] != needle[0]) continue
        var i = 0
        for (j in start until haystack.length) {
            if (haystack[j] == needle[i]) {
                i++
                if (i == needle.length) {
                    best = minOf(best, j - start + 1)
                    break
                }
            }
        }
    }
    return best
}

// Exact whole titles only. Every entry in this list is a known Japanese main series.
private val aliases = listOf(
    listOf("火影忍者", "Naruto", "ナルト"),
    listOf("葬送的芙莉莲", "Frieren", "Frieren Beyond Journey's End", "葬送のフリーレン"),
    listOf("咒术回战", "Jujutsu Kaisen", "呪術廻戦"),
    listOf("进击的巨人", "Attack on Titan", "進撃の巨人"),
    listOf("电锯人", "Chainsaw Man", "チェンソーマン"),
).associateBy { normalizedTitle(it.first()) }

private val aliasKeys = aliases.flatMap { (key, names) -> names.map { normalizedTitle(it) to key } }.toMap()

internal fun titleKey(value: String): String = normalizedTitle(value).let { aliasKeys[it] ?: it }

// Ranking only: never use relaxed aliases to merge work identity.
internal fun rankingAliases(query: String): List<String> =
    (aliases[titleKey(query)] ?: listOf(query)).map(::normalizedWords).filter { it.isNotEmpty() }

// Side stories, sequels, novels and spin-offs share a title but are different works.
private val derivativeMarkers = listOf(
    "外传", "外傳", "番外", "续篇", "續篇", "续集", "續集", "第二部", "第2部", "新章", "新篇", "后篇", "後篇",
    "小说", "小說", "同人", "剧场版", "劇場版", "总集篇", "總集篇", "特别篇", "特別篇", "前传", "前傳",
    "side story", "sidestory", "spin off", "spin-off", "sequel", "remake", "gaiden", "anthology", "novel",
    "doujin", "oneshot", "one shot",
    "외전", "번외", "후속작", "시즌 2", "스핀오프", "소설", "外伝", "スピンオフ", "続編", "リメイク", "小説", "同人誌", "劇場版", "2nd season", "season 2",
).map { normalizedTitle(it) }.filter { it.isNotEmpty() }.distinct()

/** Markers present in a title. Two titles with different marker sets are never the same work. */
internal fun derivativeSignature(value: String): String {
    val compact = normalizedTitle(value)
    return derivativeMarkers.filter { it in compact }.sorted().joinToString("+")
}

// Keep the separators inside edition numbers that compact title normalization would erase.
private val editionNumberPattern = Regex("\\p{Nd}+(?:[\\p{P}\\p{Z}\\s]+\\p{Nd}+)*")

private fun editionNumbers(value: String): List<String> =
    editionNumberPattern.findAll(Normalizer.normalize(value, Normalizer.Form.NFKC)).map { it.value }.toList()

private val creditAliases = mapOf(
    normalizedWords("芥見下々") to normalizedWords("芥见下下"),
    normalizedWords("Gege Akutami") to normalizedWords("芥见下下"),
)

private fun String?.creditKey(): String? = this?.let(::normalizedWords)
    ?.takeUnless { it in unknownCredits }
    ?.let { creditAliases[it] ?: it }

internal fun isChineseLanguageTag(language: String): Boolean =
    language.lowercase(Locale.ROOT).replace('_', '-').let { it == "zh" || it.startsWith("zh-") }

internal fun WorkVariant.isChinese(): Boolean = isChineseLanguageTag(language)

/** Title script is a display hint only. Never infer chapter language or identity from it. */
internal fun String.hasHanTitle(): Boolean = any { it in '一'..'鿿' } &&
    none { it in 'ぁ'..'ヿ' || it in '가'..'힣' }

internal fun String.hasJapaneseKana(): Boolean = any { it in 'ぁ'..'ヿ' || it in '\uFF66'..'\uFF9F' }

internal fun String.hasKoreanHangul(): Boolean = any {
    it in '가'..'힣' || it in '\u1100'..'\u11FF' || it in '\u3130'..'\u318F'
}

internal fun languagePriority(language: String): Int {
    val tag = language.lowercase(Locale.ROOT).replace('_', '-')
    return when {
        tag in setOf("zh-tw", "zh-hk", "zh-mo") || tag.startsWith("zh-hant") -> 1
        tag == "zh" || tag.startsWith("zh-") -> 0
        tag == "all" -> 2
        else -> 3
    }
}

internal fun WorkVariant.readingPriority(): Int = languagePriority(language)

/** Stable card-level key for auxiliary lookups such as chapter counts. */
internal val WorkVariant.chapterCountKey: String get() = "$sourceId:${manga.url}"

/** Only a confirmed group from clusterWorks is eligible for automatic initial selection. */
internal fun ManyuWork.canSelectInitialEdition(): Boolean =
    !possibleMatch && variants.size > 1 && sourceCount == variants.size &&
        variants.map { it.manga.author.creditKey() }.distinct().singleOrNull() != null &&
        variants.mapNotNull { it.manga.artist.creditKey() }.distinct().size <= 1

/** Representative for a single display lookup; does not grant chapter equivalence. */
internal fun ManyuWork.chapterCountVariant(): WorkVariant =
    variants.firstOrNull { it.isChinese() } ?: representative

/** Keep the original query and at most one language-appropriate exact alternate per source. */
internal fun alternateWorkQuery(query: String, language: String): String? {
    val names = aliases[titleKey(query)]
    val lang = language.lowercase(Locale.ROOT).replace('_', '-')
    val alternate = when {
        languagePriority(lang) == 1 ->
            requireNotNull(simplifiedToTraditional.get()).transliterate(names?.first() ?: query)
        lang == "zh" || lang.startsWith("zh-") ->
            requireNotNull(traditionalToSimplified.get()).transliterate(names?.first() ?: query)
        lang == "ja" -> names?.last()
        lang == "en" -> names?.get(1)
        else -> null
    }
    return alternate?.takeUnless { it.equals(query.trim(), ignoreCase = true) }
}

/**
 * Keep cards in the order their first variants appeared, and keep each card's variants in input order.
 * Every grouped edition retains its original source and manga identity.
 */
internal fun groupWorks(variants: List<WorkVariant>, queryTitles: Set<String> = emptySet()): List<ManyuWork> {
    val unique = variants.distinctBy { it.key }
    val positions = unique.withIndex().associate { (index, variant) -> variant.key to index }
    val linkedKey = queryTitles.minOrNull()
    return unique.groupBy { variant ->
        val title = variant.manga.title
        val key = titleKey(title)
        // Metadata can bridge languages only when clusterWorks also verifies the credits.
        // Keep names without credits separate, except for the existing curated tentative groups.
        val identity = if (key in queryTitles && queryTitles.size > 1 && variant.manga.author.creditKey() != null) {
            if (key in aliases) key else "alias:$linkedKey"
        } else {
            key
        }
        Triple(identity, derivativeSignature(title), editionNumbers(title))
    }
        .flatMap { (key, matches) ->
            if (key.first.isEmpty()) matches.map { ManyuWork(listOf(it)) } else clusterWorks(matches, key.first in aliases)
        }
        .sortedBy { positions.getValue(it.representative.key) }
}

private data class CreditedVariant(val variant: WorkVariant, val author: String?, val artist: String?)

private fun clusterWorks(matches: List<WorkVariant>, knownTitle: Boolean): List<ManyuWork> {
    if (matches.size == 1) return listOf(ManyuWork(matches))
    val entries = matches.map { CreditedVariant(it, it.manga.author.creditKey(), it.manga.artist.creditKey()) }
    val byAuthor = entries.groupBy { it.author }

    // Curated titles can support a tentative match when the entire title bucket is unambiguous.
    if (knownTitle && null in byAuthor && byAuthor.keys.count { it != null } <= 1 &&
        entries.mapNotNull { it.artist }.distinct().size <= 1 && matches.distinctBy { it.sourceId }.size == matches.size
    ) {
        return listOf(ManyuWork(matches, possibleMatch = true))
    }

    return byAuthor.flatMap { (author, members) ->
        if (author == null) {
            members.map { ManyuWork(listOf(it.variant)) }
        } else {
            val byArtist = members.groupBy { it.artist }
            if (byArtist.keys.count { it != null } <= 1) {
                mergeAcrossSources(members)
            } else {
                byArtist.flatMap { (artist, editions) ->
                    if (artist == null) editions.map { ManyuWork(listOf(it.variant)) } else mergeAcrossSources(editions)
                }
            }
        }
    }
}

private fun mergeAcrossSources(entries: List<CreditedVariant>): List<ManyuWork> {
    // Leave all indistinguishable editions from a contested source on their original cards.
    val bySource = entries.groupBy { it.variant.sourceId }
    val (unambiguous, contested) = bySource.values.partition { it.size == 1 }
    val merged = unambiguous.map { it.single().variant }
    return listOfNotNull(merged.takeIf { it.isNotEmpty() }?.let { ManyuWork(it) }) +
        contested.flatten().map { ManyuWork(listOf(it.variant)) }
}
