package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.work.hasHanTitle
import eu.kanade.tachiyomi.ui.work.normalizedTitle
import eu.kanade.tachiyomi.ui.work.titleKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** Budget shared by all sources for a query. Requests for the first page are always allowed. */
internal class SearchBudget(limit: Int = 8) {
    private val left = AtomicInteger(limit)
    fun take(): Boolean = left.getAndDecrement() > 0
}

internal data class PageHits(val titles: List<SManga>, val incomplete: Boolean)

internal suspend fun collectSearchPages(
    query: String,
    primary: String,
    names: List<String>,
    budget: SearchBudget,
    fallback: String = query,
    preferHan: Boolean = false,
    fetch: suspend (String, Int) -> MangasPage,
): PageHits {
    val exact = (names + query).mapTo(hashSetOf(), ::titleKey)
    val normalizedQuery = normalizedTitle(query)
    val normalizedAliases = (names + query).map(::normalizedTitle).filter { it.isNotEmpty() }.distinct()
    val titles = linkedMapOf<String, SManga>()
    var incomplete = false
    var attempts = 0
    var matched = false
    var anyExact = false
    var relevantCount = 0

    fun isRelevantTitle(title: String): Boolean {
        val key = titleKey(title)
        if (key in exact) return true
        val norm = normalizedTitle(title)
        if (norm.isEmpty()) return false
        return normalizedAliases.any { alias -> alias in norm || norm in alias }
    }

    fun needsFallback() = primary != fallback && (!anyExact || (preferHan && fallback.hasHanTitle()))
    fun broadSatisfied() = normalizedQuery.length <= 2 && relevantCount >= 4

    suspend fun load(text: String, page: Int): Boolean {
        if (attempts > 0 && (attempts >= 3 || !budget.take())) {
            // Stopping optional extra pagination due to shared budget is not a source error;
            // only mark incomplete if we couldn't even collect any titles via a fallback query.
            if (titles.isEmpty()) incomplete = true
            return false
        }
        attempts++
        val result = try {
            withTimeoutOrNull(if (attempts == 1) 8_000L else 3_000L) { fetch(text, page) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
        if (result == null) {
            incomplete = true
            return false
        }
        val before = titles.size
        for (item in result.mangas) {
            if (item.url.isBlank() || item.title.isBlank()) continue
            val hit = titleKey(item.title) in exact
            if (hit) anyExact = true
            val preferred = hit && (!preferHan || item.title.hasHanTitle())
            val previous = titles[item.url]
            if (previous == null) {
                if (isRelevantTitle(item.title)) relevantCount++
                titles[item.url] = item
            } else if (preferred || (hit && titleKey(previous.title) !in exact)) {
                titles[item.url] = item
            }
            if (preferred) matched = true
        }
        return result.hasNextPage && titles.size > before
    }
    val more = load(primary, 1)
    if (!matched && needsFallback()) {
        // Prefer trying the Simplified/Traditional (or original) fallback page 1 before
        // spending budget on primary page 2.
        val moreFallback = load(fallback, 1)
        if (!matched && !broadSatisfied()) {
            if (moreFallback && (!anyExact || (preferHan && fallback.hasHanTitle()))) {
                load(fallback, 2)
            } else if (more) {
                load(primary, 2)
            }
        }
    } else if (!matched && more && !broadSatisfied()) {
        val again = load(primary, 2)
        // Skip page 3 when neither page 1 nor page 2 returned any relevant titles.
        if (!matched && again && relevantCount > 0 && !broadSatisfied()) {
            load(primary, 3)
        }
    }
    // Reserve room for late exact hits before applying the per-source storage cap.
    val ranked = titles.values.sortedBy {
        when {
            titleKey(it.title) !in exact -> 2
            preferHan && !it.title.hasHanTitle() -> 1
            else -> 0
        }
    }
    return PageHits(ranked.take(60), incomplete)
}
