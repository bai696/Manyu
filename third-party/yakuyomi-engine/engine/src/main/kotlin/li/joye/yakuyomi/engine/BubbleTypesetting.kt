package li.joye.yakuyomi.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Only blocks with a complete layout and a bounded erase patch alter the page. */
internal object BubbleTypesetting {
    data class Result(val bitmap: Bitmap?, val eraseMs: Long, val layoutMs: Long)
    private data class BubblePetal(
        val index: Int,
        val region: TextRegion,
        val shape: BubbleMask?,
        val background: Int?,
    ) {
        val id = region.lines.map { it.quad }
        val source = RectF(region.x0, region.y0, region.x1, region.y1)
        val eraseBounds = RectF(
            floor(source.left) - 3, floor(source.top) - 3,
            ceil(source.right) + 4, ceil(source.bottom) + 4,
        )
    }

    private data class BubbleCluster(val petals: List<BubblePetal>, val uncertainBridge: Boolean)
    private data class LayoutPlan(val bounds: RectF, val size: Int, val draw: (Canvas) -> Unit)

    suspend fun render(
        page: Bitmap,
        regions: List<TextRegion>,
        textMask: Bitmap,
        config: RenderConfig,
        face: Typeface?,
        translated: Set<TextRegion> = regions.toSet(),
    ): Result {
        val started = android.os.SystemClock.elapsedRealtime()
        val petals = regions.mapIndexed { index, region ->
            currentCoroutineContext().ensureActive()
            val shape = if (abs(region.angle) < 8f) {
                BubbleMask.extract(page, region)?.takeIf { encloses(it, region) }
                    ?: boundedShape(page, region, emptyList())
            } else {
                null
            }
            val background = shape?.let { BubblePatch.background(page, it, listOf(region)) }
            BubblePetal(index, region, shape, background)
        }
        val clusters = clusters(page, textMask, petals)
        var output: Bitmap? = null
        var eraseMs = 0L
        val occupied = mutableListOf<RectF>()
        val fontSizes = mutableListOf<Int>()
        var usedArea = 0L
        var availableArea = 0L
        try {
            for (cluster in clusters) {
                currentCoroutineContext().ensureActive()
                val members = cluster.petals
                if (cluster.uncertainBridge) {
                    android.util.Log.i(
                        "ManyuBubbleLayout",
                        "uncertainCluster=${members.joinToString(",") { it.index.toString() }}",
                    )
                }
                fun rejected(reason: String) {
                    report(members, reason)
                }

                if (members.map { it.id }.toSet().size != members.size) {
                    rejected("duplicate_id")
                    continue
                }
                if (members.any { it.region !in translated || it.region.translatedText.isBlank() }) {
                    rejected("missing_translation")
                    continue
                }
                if (members.any { petal -> members.any { other ->
                            petal !== other && RectF.intersects(petal.source, other.source)
                        }
                    }
                ) {
                    rejected("cross_petal_region")
                    continue
                }

                // Existing OCR regions define the units. A shared or uncertain outline must
                // have a separately bounded interior for every member before it can be edited.
                val mapped = members.mapNotNull { petal ->
                    val neighbors = members.filter { it !== petal }
                    val shape = petal.shape?.takeUnless { original ->
                        neighbors.any { encloses(original, it.region) }
                    } ?: boundedShape(page, petal.region, neighbors.map { it.region })
                    shape?.takeIf { interior ->
                        neighbors.none { containsCenter(interior, it.region) }
                    }?.let { interior ->
                        val background = if (interior === petal.shape) petal.background
                        else BubblePatch.background(page, interior, listOf(petal.region))
                        petal.copy(shape = interior, background = background)
                    }
                }
                if (mapped.size != members.size) {
                    rejected("unassigned_petal")
                    continue
                }
                if (mapped.any { petal ->
                        petal.background?.let { BubbleTopology.crosses(page, textMask, petal.region, it) } == true
                    }
                ) {
                    rejected("source_crosses_barrier")
                    continue
                }
                val plans = mapped.mapNotNull { petal ->
                    plan(petal, config, face)?.let { petal to it }
                }
                if (plans.size != mapped.size) {
                    rejected("layout_failed")
                    continue
                }
                if (plans.any { (petal, layout) ->
                        occupied.any { RectF.intersects(it, layout.bounds) || RectF.intersects(it, petal.eraseBounds) } ||
                            plans.any { (other, otherLayout) ->
                                other.index != petal.index && (
                                    RectF.intersects(layout.bounds, otherLayout.bounds) ||
                                        (cluster.uncertainBridge &&
                                            (RectF.intersects(layout.bounds, other.eraseBounds) ||
                                                RectF.intersects(petal.eraseBounds, other.eraseBounds)))
                                    )
                            } ||
                            petals.any { other ->
                                other.index != petal.index && (
                                    RectF.intersects(layout.bounds, other.source) ||
                                        RectF.intersects(petal.eraseBounds, other.source)
                                    )
                            }
                    }
                ) {
                    rejected("overlap")
                    continue
                }

                val eraseStarted = android.os.SystemClock.elapsedRealtime()
                val patches = mapped.mapNotNull { petal ->
                    BubblePatch.prepare(page, textMask, checkNotNull(petal.shape), listOf(petal.region))
                }
                if (patches.size != mapped.size) {
                    eraseMs += android.os.SystemClock.elapsedRealtime() - eraseStarted
                    rejected("erase_unavailable")
                    continue
                }
                val target = output ?: page.copy(Bitmap.Config.ARGB_8888, true).also { output = it }
                patches.forEach { it.applyTo(target) }
                eraseMs += android.os.SystemClock.elapsedRealtime() - eraseStarted
                val canvas = Canvas(target)
                for ((petal, layout) in plans) {
                    layout.draw(canvas)
                    occupied += layout.bounds
                    fontSizes += layout.size
                    usedArea += (layout.bounds.width() * layout.bounds.height()).toLong()
                    availableArea += checkNotNull(petal.shape).area
                }
                if (cluster.uncertainBridge) {
                    android.util.Log.i(
                        "ManyuBubbleLayout",
                        "conditionalCommit=${members.joinToString(",") { it.index.toString() }}",
                    )
                }
                report(members, "placed")
            }
            android.util.Log.i(
                "ManyuBubbleLayout",
                "regions=${regions.size} candidates=${clusters.size} placed=${occupied.size} " +
                    "fontPx=${fontSizes.joinToString(",")} usedPx=$usedArea availablePx=$availableArea",
            )
            return Result(output, eraseMs, android.os.SystemClock.elapsedRealtime() - started - eraseMs)
        } catch (error: Throwable) {
            output?.recycle()
            throw error
        }
    }

    private fun report(petals: List<BubblePetal>, reason: String) {
        android.util.Log.i("ManyuBubbleLayout", "petals=${petals.joinToString(",") { it.index.toString() }} reason=$reason")
    }

    private suspend fun clusters(page: Bitmap, textMask: Bitmap, petals: List<BubblePetal>): List<BubbleCluster> {
        val links = List(petals.size) { mutableListOf<Int>() }
        val uncertain = BooleanArray(petals.size)
        for (i in petals.indices) {
            currentCoroutineContext().ensureActive()
            for (j in i + 1 until petals.size) {
                val a = petals[i]
                val b = petals[j]
                val related = related(a, b)
                val bridge = if (a.shape != null && b.shape != null && a.background != null && b.background != null) {
                    BubbleTopology.bridge(
                        page, textMask, BubbleTopology.Interior(a.shape, a.background, a.source),
                        BubbleTopology.Interior(b.shape, b.background, b.source), related,
                    )
                } else {
                    BubbleTopology.Bridge.NONE
                }
                if (!related && bridge == BubbleTopology.Bridge.NONE) continue
                links[i] += j
                links[j] += i
                if (bridge != BubbleTopology.Bridge.CONTINUOUS) {
                    uncertain[i] = true
                    uncertain[j] = true
                }
            }
        }
        val visited = BooleanArray(petals.size)
        return buildList {
            for (first in petals.indices) {
                if (visited[first]) continue
                val members = mutableListOf(first)
                visited[first] = true
                var index = 0
                while (index < members.size) {
                    for (neighbor in links[members[index++]]) {
                        if (visited[neighbor]) continue
                        visited[neighbor] = true
                        members += neighbor
                    }
                }
                add(BubbleCluster(members.map(petals::get), members.any { uncertain[it] }))
            }
        }
    }

    private fun related(a: BubblePetal, b: BubblePetal): Boolean =
        a.id == b.id || RectF.intersects(a.source, b.source) ||
            a.shape?.let { containsCenter(it, b.region) } == true ||
            b.shape?.let { containsCenter(it, a.region) } == true ||
            (a.shape != null && b.shape != null && shapesIntersect(a.shape, b.shape))

    private fun boundedShape(page: Bitmap, region: TextRegion, others: List<TextRegion>): BubbleMask? {
        val rect = BubbleBounds.find(page, region, others) ?: return null
        val left = ceil(rect.left).toInt()
        val right = floor(rect.right).toInt()
        val top = ceil(rect.top).toInt()
        val bottom = floor(rect.bottom).toInt()
        if (right - left < 12 || bottom - top < 12) return null
        return BubbleMask(left, top, right, bottom, Array(bottom - top) { intArrayOf(left, right) })
            .takeIf { encloses(it, region) }
    }

    private fun plan(petal: BubblePetal, cfg: RenderConfig, face: Typeface?): LayoutPlan? {
        val mask = checkNotNull(petal.shape)
        val vertical = when (cfg.orientation) {
            TextOrientation.AUTO -> petal.region.direction == "v"
            TextOrientation.VERTICAL -> true
            TextOrientation.HORIZONTAL -> false
        }
        val text = petal.region.translatedText
            .replace(Regex("['’]([?!？！])['’]"), "$1").trim()
        if (text.isEmpty()) return null
        val sourceSizes = petal.region.lines.map { line ->
            val xs = line.quad.map { it.x }
            val ys = line.quad.map { it.y }
            if (vertical) xs.max() - xs.min() else ys.max() - ys.min()
        }.filter { it >= 5 }.sorted()
        val sourceSize = sourceSizes.getOrNull(sourceSizes.size / 2) ?: return null
        val maxSize = minOf(cfg.fontSizeMax, (sourceSize * 1.08f).roundToInt())
        val minSize = maxOf(cfg.fontSizeMin, (sourceSize * 0.47f).roundToInt())
        val background = petal.background ?: return null
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = face
            color = if (Color.luminance(background) > 0.32f) Color.BLACK else Color.WHITE
        }
        val stroke = Paint(paint)
        val cx = (mask.left + mask.right) / 2f
        val cy = (mask.top + mask.bottom) / 2f
        val width = mask.width
        val cells = if (vertical) Renderer.toVerticalCells(text, cfg.tateChuYoko) else emptyList()
        for (size in maxSize downTo minSize) {
            paint.textSize = size.toFloat()
            stroke.textSize = size.toFloat()
            if (vertical) {
                val step = size * 1.24f
                val maxRows = (mask.height * .92f / step).toInt().coerceAtMost(cells.size)
                for (rows in maxRows downTo maxOf(1, maxRows - 7)) {
                    val cols = Renderer.splitColumnsV(cells, rows)
                    if (cols.drop(1).any { it.first().first() in NO_LINE_START }) continue
                    val bounds = centered(cx, cy, cols.size * step, cols.maxOf { it.size } * step)
                    if (!fits(mask, bounds)) continue
                    return LayoutPlan(bounds, size) { canvas ->
                        cols.forEachIndexed { x, column ->
                            column.forEachIndexed { y, glyph ->
                                val px = bounds.right - (x + .5f) * step
                                val py = bounds.top + (y + .5f) * step
                                if (glyph.length > 1 && glyph.all { it.isLetterOrDigit() && it.code < 128 || it in "!?" }) {
                                    Renderer.drawTateChuYoko(canvas, glyph, px, py, size.toFloat(), paint, stroke, false)
                                } else {
                                    Renderer.drawCharVertical(canvas, glyph, px, py, paint, stroke, false)
                                }
                            }
                        }
                    }
                }
            } else {
                for (fraction in listOf(.90f, .79f, .66f, .53f)) {
                    val lineWidth = (width * fraction).toInt().coerceAtLeast(1)
                    val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, lineWidth)
                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                        .setIncludePad(false)
                        .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
                        .build()
                    val actualWidth = (0 until layout.lineCount).maxOf { layout.getLineWidth(it) }
                    val bounds = centered(cx, cy, actualWidth + 2, layout.height.toFloat())
                    if (layout.getLineEnd(layout.lineCount - 1) != text.length || !fits(mask, bounds)) continue
                    return LayoutPlan(bounds, size) { canvas ->
                        canvas.save()
                        canvas.translate(cx - lineWidth / 2f, bounds.top)
                        layout.draw(canvas)
                        canvas.restore()
                    }
                }
            }
        }
        return null
    }

    private fun centered(x: Float, y: Float, w: Float, h: Float) = RectF(x - w / 2, y - h / 2, x + w / 2, y + h / 2)

    private fun fits(mask: BubbleMask, bounds: RectF): Boolean {
        val padding = maxOf(2, (minOf(mask.width, mask.height) * .045f).roundToInt())
        for (y in floor(bounds.top).toInt() - padding until ceil(bounds.bottom).toInt() + padding) {
            val span = mask.spanAt(y) ?: return false
            if (bounds.left - padding < span[0] || bounds.right + padding >= span[1]) return false
        }
        return true
    }

    private fun encloses(mask: BubbleMask, region: TextRegion): Boolean {
        return containsCenter(mask, region) &&
            region.x0 >= mask.left - 4 && region.x1 <= mask.right + 4 &&
            region.y0 >= mask.top - 4 && region.y1 <= mask.bottom + 4
    }

    private fun containsCenter(mask: BubbleMask, region: TextRegion): Boolean {
        val span = mask.spanAt(region.cy.toInt()) ?: return false
        return region.cx in span[0].toFloat()..span[1].toFloat()
    }

    private fun shapesIntersect(first: BubbleMask, second: BubbleMask): Boolean =
        (maxOf(first.top, second.top) until minOf(first.bottom, second.bottom)).any { y ->
            val a = first.spanAt(y)!!
            val b = second.spanAt(y)!!
            minOf(a[1], b[1]) > maxOf(a[0], b[0])
        }

    private const val NO_LINE_START = "、。，．：；！？!?)]）〕】｝」』》〉…‥ー"
}
