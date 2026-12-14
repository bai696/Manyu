package eu.kanade.tachiyomi.data.translation

internal data class PageName(val src: String, val zh: String, val kind: String)

internal class NameResolver(history: List<VisionName>, fixed: Map<String, String>, page: List<PageName>) {
    private val prior = history.associateBy { it.src }
    private val mappings = buildList {
        addAll(page.filter { it.src.isNotBlank() && it.zh.isNotBlank() })
        // A batch may identify a pair missing from the original page metadata.
        for (name in history) {
            if (name.src !in fixed && !name.usable) continue
            if (name.src in fixed) add(PageName(name.src, name.zh, name.kind))
            if (name.otherKind == name.kind && name.alternative.isNotBlank()) {
                add(PageName(name.src, name.alternative, name.kind))
            }
        }
    }.distinct()
    private val chosen = mappings.groupBy { it.src }.mapValues { (src, rows) ->
        val old = prior[src]
        when {
            src in fixed -> fixed[src]
            rows.map { it.kind }.distinct().size != 1 -> null
            old == null -> rows.first().zh
            !old.usable || old.kind != rows.first().kind -> null
            else -> old.zh
        }
    }

    fun correct(source: String, translation: String): String {
        // Require a source and a Chinese mention in the same bubble. Avoid replacing
        // substrings of longer names, homonyms, ambiguous matches and chained edits.
        val mentions = mappings.filter { it.zh in translation }
        val edits = mutableMapOf<String, String>()
        for (row in mentions) {
            val to = chosen[row.src] ?: continue
            if (to == row.zh || row.zh.length < 2 || row.src !in source || to.isBlank()) continue
            if (mentions.any { it.src != row.src && row.zh in it.zh }) continue
            if (mentions.any { it.zh != row.zh && row.zh in it.zh }) continue
            if (mappings.any { it.src != row.src && row.src in it.src && it.src in source }) continue
            if (row.src.all { it.code < 128 } &&
                !Regex("(?<![A-Za-z0-9_])" + Regex.escape(row.src) + "(?![A-Za-z0-9_])").containsMatchIn(source)) continue
            if (translation.indexOf(row.zh) != translation.lastIndexOf(row.zh)) continue
            if (to in translation) continue
            edits[row.zh] = to
        }
        if (edits.isEmpty()) return translation
        val pattern = Regex(edits.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) })
        return pattern.replace(translation) { edits.getValue(it.value) }.takeIf { it.length <= 500 } ?: translation
    }
}
