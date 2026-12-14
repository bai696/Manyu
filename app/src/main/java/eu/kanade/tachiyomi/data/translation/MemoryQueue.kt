package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
internal data class MemoryLine(val src: String, val zh: String)

@Serializable
internal data class MemoryPage(val chapter: Long, val index: Int, val hash: String, val lines: List<MemoryLine>)

@Serializable
internal data class MemoryBatch(
    val pages: List<MemoryPage>,
    val token: String = UUID.randomUUID().toString(),
    var submitted: Boolean = false,
    var result: String? = null,
    var blocked: Boolean = false,
)

@Serializable
internal class MemoryQueue {
    val waiting = mutableListOf<MemoryPage>()
    val closed = mutableSetOf<Long>()
    val completed = mutableSetOf<String>()
    var active: MemoryBatch? = null
    var analyzed = 0
    var skipped = 0
    var lastSummary = ""

    fun add(page: MemoryPage, last: Boolean) {
        if (last && waiting.any { it.chapter == page.chapter }) closed.add(page.chapter)
        if (page.hash in completed || waiting.any { it.hash == page.hash } ||
            active?.pages?.any { it.hash == page.hash } == true
        ) return
        waiting.removeAll { it.chapter == page.chapter && it.index == page.index }
        waiting.add(page)
        if (last) closed.add(page.chapter)
    }

    fun next(): MemoryBatch? {
        active?.let { return it }
        val chapter = waiting.groupBy { it.chapter }.values.firstOrNull {
            it.size >= 10 || it.first().chapter in closed
        } ?: return null
        val ordered = chapter.sortedBy { it.index }.take(10)
        var cost = 0
        val pages = ordered.takeWhile { page ->
            cost += page.lines.sumOf { it.src.length + it.zh.length + 60 }
            cost <= 80000
        }.ifEmpty { ordered.take(1) }
        if (pages.size < ordered.size) closed.add(pages.first().chapter)
        waiting.removeAll(pages.toSet())
        if (chapter.size == pages.size) closed.remove(pages.first().chapter)
        return MemoryBatch(pages).also { active = it }
    }

    fun finish(token: String, skip: Boolean, summary: String) {
        val batch = active ?: return
        if (batch.token != token) return
        completed.addAll(batch.pages.map { it.hash })
        if (skip) skipped += batch.pages.size else analyzed += batch.pages.size
        lastSummary = summary
        active = null
    }
}
