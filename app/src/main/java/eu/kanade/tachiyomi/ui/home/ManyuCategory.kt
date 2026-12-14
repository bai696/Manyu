package eu.kanade.tachiyomi.ui.home

import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.work.ManyuWork
import eu.kanade.tachiyomi.ui.work.normalizedWords

internal enum class ManyuCategory(
    val label: String,
    vararg aliases: String,
    private val status: Int? = null,
) {
    Japanese("日漫", "日本漫画", "日本", "Japanese", "Japanese manga"),
    Chinese("国漫", "国产漫画", "中国漫画", "Chinese", "Chinese comics", "Manhua"),
    Korean("韩漫", "韩国漫画", "韩国", "Korean", "Korean comics", "Manhwa"),
    Action("热血", "Action"),
    Adventure("冒险", "Adventure"),
    Fantasy("奇幻", "魔幻", "Fantasy"),
    Romance("恋爱", "爱情", "Romance"),
    Mystery("悬疑", "推理", "Mystery"),
    School("校园", "School", "School life"),
    SliceOfLife("日常", "生活", "Slice of life"),
    ScienceFiction("科幻", "Sci-Fi", "Science Fiction"),
    Ongoing("连载", status = SManga.ONGOING),
    Completed("完结", status = SManga.COMPLETED),
    ;

    private val tags by lazy { (listOf(label) + aliases).map(::normalizedWords).toSet() }

    internal fun matchesLabel(value: String): Boolean = normalizedWords(value) in tags

    fun matches(work: ManyuWork): Boolean {
        if (work.possibleMatch) return matchesVariant(work.representative.manga)
        if (status == null) return work.variants.any { matchesVariant(it.manga) }
        val knownStatuses = work.variants.map { it.manga.status }.filter { it != SManga.UNKNOWN.toLong() }.toSet()
        return knownStatuses == setOf(status.toLong())
    }

    private fun matchesVariant(manga: tachiyomi.domain.manga.model.Manga): Boolean =
        status?.let { manga.status == it.toLong() }
            ?: manga.genre.orEmpty().any { normalizedWords(it) in tags }
}
