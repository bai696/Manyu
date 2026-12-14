package li.joye.manyu.overlay

import java.text.BreakIterator
import java.util.Locale
import kotlin.math.min

/** A vertical column cell: either one grapheme or a tate-chu-yoko ASCII run. */
data class VerticalCell(val text: String, val tateChuYoko: Boolean)

object VerticalText {
    /** Characters that may not start a line or column (kinsoku shori). */
    const val NO_START = "、。，．：；！？”’）〕】｝」』》〉…‥ーゝゞヽヾ々ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮ"

    private const val MAX_TCY = 4

    fun graphemes(text: String): List<String> {
        val breaker = BreakIterator.getCharacterInstance(Locale.SIMPLIFIED_CHINESE)
        breaker.setText(text)
        val out = ArrayList<String>(text.length)
        var from = breaker.first()
        var to = breaker.next()
        while (to != BreakIterator.DONE) {
            out.add(text.substring(from, to))
            from = to
            to = breaker.next()
        }
        return out
    }

    private fun isTcyChar(c: Char): Boolean =
        c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c == '!' || c == '?'

    /** Port of Renderer.toVerticalCells: ASCII runs of 2..4 become one horizontal-in-vertical cell. */
    fun toVerticalCells(text: String, enabled: Boolean = true): List<VerticalCell> {
        val graphemes = graphemes(text.filter { it != '\n' })
        if (!enabled) return graphemes.map { VerticalCell(it, false) }
        val cells = ArrayList<VerticalCell>(graphemes.size)
        var i = 0
        while (i < graphemes.size) {
            var j = i
            while (j < graphemes.size && graphemes[j].singleOrNull()?.let(::isTcyChar) == true) j++
            if (j - i in 2..MAX_TCY) {
                cells.add(VerticalCell(graphemes.subList(i, j).joinToString(""), true))
                i = j
            } else {
                cells.add(VerticalCell(graphemes[i], false))
                i++
            }
        }
        return cells
    }

    /** Port of Renderer.splitColumnsV, including the +2 kinsoku overflow cap. */
    fun splitColumns(cells: List<VerticalCell>, cellsPerColumn: Int): List<List<VerticalCell>> {
        val columns = ArrayList<List<VerticalCell>>()
        var i = 0
        val n = cells.size
        val cpc = cellsPerColumn.coerceAtLeast(1)
        while (i < n) {
            var end = min(i + cpc, n)
            var extend = 0
            while (end < n && cells[end].text.length == 1 && cells[end].text[0] in NO_START && extend < 2) {
                end++
                extend++
            }
            columns.add(cells.subList(i, end).toList())
            i = end
        }
        return columns
    }

    /** Greedy CJK line wrapping with a line-start prohibition pass. Width is in page pixels. */
    fun wrapHorizontal(text: String, width: Float, size: Float, fonts: FontMetrics): List<String> {
        val flat = text.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
        if (flat.isEmpty()) return emptyList()
        val pieces = graphemes(flat)
        val lines = ArrayList<String>()
        val current = StringBuilder()
        for (piece in pieces) {
            val candidate = current.toString() + piece
            if (current.isNotEmpty() && fonts.advance(candidate, size) > width) {
                lines.add(current.toString())
                current.setLength(0)
            }
            current.append(piece)
            // A single grapheme wider than the bubble: keep it, do not split surrogate pairs.
        }
        if (current.isNotEmpty()) lines.add(current.toString())

        // Move whole graphemes, never a UTF-16 half. Keep punctuation attached
        // and avoid an isolated final glyph without overflowing the next line.
        for (i in lines.lastIndex downTo 1) {
            val prev = graphemes(lines[i - 1]).toMutableList()
            var head = lines[i]
            val orphan = i == lines.lastIndex && graphemes(head).size == 1 && prev.size >= 4
            var moved = false
            while (head.isNotEmpty() && prev.size > 1 &&
                (head.first() in NO_START || (orphan && !moved) || prev.last() in listOf("（","「","“","《","【"))) {
                val proposed = prev.last() + head
                if (fonts.advance(proposed, size) > width) break
                if (prev.last().first() in NO_START && head.first() !in NO_START) break
                head = proposed
                prev.removeAt(prev.lastIndex)
                moved = true
            }
            lines[i - 1] = prev.joinToString("")
            lines[i] = head
        }
        return lines.map { it.trim() }.filter { it.isNotEmpty() }
    }
}
