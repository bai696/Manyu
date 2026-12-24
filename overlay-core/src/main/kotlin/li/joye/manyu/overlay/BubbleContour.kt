package li.joye.manyu.overlay

import kotlin.math.*

data class BubbleContour(val top: Int, val rows: List<IntRange>) {
    // The same conservative intersection is used for ink and background.
    fun band(y0: Int, y1: Int, inset: Int): Box? {
        if (y0 - inset < top || y1 + inset > top + rows.size || y1 <= y0) return null
        var l = 0
        var r = Int.MAX_VALUE
        for (y in y0 - inset until y1 + inset) {
            val row = rows[y - top]
            l = max(l, row.first + inset)
            r = min(r, row.last + 1 - inset)
        }
        return if (l < r) Box(l.toFloat(), y0.toFloat(), r.toFloat(), y1.toFloat()) else null
    }

    fun coverage(
        source: Box,
        pageWidth: Int,
        pageHeight: Int,
        padXRatio: Float = 0.065f,
        padYRatio: Float = 0.065f,
        maxPadX: Float = 12f,
        maxPadY: Float = 12f,
    ): List<Box>? {
        if (rows.size !in 12..4096 || top < 0 || top + rows.size > pageHeight) return null
        val area = rows.sumOf { it.last + 1 - it.first }
        if (area.toFloat() !in source.area * 0.96f..source.area * 6f) return null
        val padX = (source.width * padXRatio).coerceIn(3f, maxPadX)
        val padY = (source.height * padYRatio).coerceIn(3f, maxPadY)
        val target = Box(
            max(0f, source.left - padX),
            max(0f, source.top - padY),
            min(pageWidth.toFloat(), source.right + padX),
            min(pageHeight.toFloat(), source.bottom + padY),
        )
        val strips = ArrayList<Box>()
        var covered = 0f
        for (y in floor(target.top).toInt() until ceil(target.bottom).toInt()) {
            val row = band(y, y + 1, 2) ?: continue
            val l = max(target.left, row.left)
            val r = min(target.right, row.right)
            if (l >= r) continue
            if (y >= source.top && y < source.bottom) {
                covered += max(0f, min(source.right,r) - max(source.left,l))
            }
            val prev = strips.lastOrNull()
            if (prev != null && prev.left == l && prev.right == r && prev.bottom == y.toFloat()) {
                strips[strips.lastIndex] = prev.copy(bottom = y + 1f)
            } else strips.add(Box(l,y.toFloat(),r,y + 1f))
        }
        return strips.takeIf { covered >= source.area * 0.85f && it.isNotEmpty() }
    }
}

internal const val closing = VerticalText.NO_START + "!?.,:;)]}—～"
private const val opening = "（「“《【『‘([{"
internal val phrases = setOf("老款","总觉","在这","打扮","果然","奇怪","怪怪","回过","过神","神来","恐怕","毕竟","款式","觉得","怎么","什么","这里","这儿","喜欢","可爱","谢谢","应该","已经","可以","我们","你们","他们","自己","就是","没有","手机","网络","危险","行动","指令","恐怕","不错","真的","因为","所以","如果","但是","时候","那个","这个","知道","一个","一下","现在")

internal fun awkward(lines: List<String>): Boolean =
    lines.zipWithNext().any { (a,b) ->
        a.isNotEmpty() && b.isNotEmpty() && (b.first() in closing ||
            a.takeLast(1)+b.take(1) in phrases || a.last()==b.first() && a.last().isLetter())
    }

// Reduce excess side bearings in repeated emphatic punctuation, keeping both glyphs.
internal fun compactScale(g: List<String>, i: Int): Float {
    val mark = g[i]
    if (mark.length != 1 || mark[0] !in "！？—…") return 1f
    return if (g.getOrNull(i-1) == mark || g.getOrNull(i+1) == mark) 0.72f else 1f
}

// Search all legal breaks for short dialogue. A phrase split costs more than uneven lines.
internal fun balanced(text: String, widths: List<Float>, size: Float, fonts: FontMetrics, compact: Boolean = false): List<String>? {
    if (text.length !in 1..90 || widths.isEmpty()) return null
    val g = VerticalText.graphemes(text)
    val n = g.size
    if (n < widths.size) return null
    val x = FloatArray(n + 1)
    for (i in g.indices) x[i+1] = x[i] + fonts.advance(g[i], size) * if (compact) compactScale(g,i) else 1f
    if (x[n] > widths.sum() + 0.01f) return null
    val cost = FloatArray(n+1)
    for (i in 1 until n) {
        val a = g[i-1].last()
        val b = g[i].first()
        cost[i] = when {
            b in closing || a in opening -> Float.POSITIVE_INFINITY
            a in "。！？；，、：…" -> -0.4f
            a.code < 128 && b.code < 128 && a.isLetterOrDigit() && b.isLetterOrDigit() -> 30f
            "$a$b" in phrases || a==b && a.isLetter() -> 12f
            else -> 0f
        }
    }
    var prior = FloatArray(n+1) { Float.POSITIVE_INFINITY }
    prior[0] = 0f
    val back = Array(widths.size) { IntArray(n+1) { -1 } }
    for ((row,w) in widths.withIndex()) {
        val scores = FloatArray(n+1) { Float.POSITIVE_INFINITY }
        for (end in row+1..n-(widths.lastIndex-row)) {
            for (start in end-1 downTo row) {
                val width = x[end]-x[start]
                if (width > w + 0.01f) break
                if (!prior[start].isFinite()) continue
                val diff = (width-x[n]/widths.size)/size
                val score = prior[start]+diff*diff+cost[end]+if (end-start==1 && n>3) 3f else 0f
                if (score < scores[end]) {
                    scores[end] = score
                    back[row][end] = start
                }
            }
        }
        prior = scores
    }
    if (!prior[n].isFinite()) return null
    var end = n
    return widths.indices.reversed().map { row ->
        val start = back[row][end]
        g.subList(start,end).joinToString("").also { end = start }
    }.reversed()
}

