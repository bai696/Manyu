@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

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
internal object HistoricalBubbleCoverage {
    data class Result(val bitmap: Bitmap, val eraseMs: Long, val layoutMs: Long)
    private data class BubbleBlock(var shape: BubbleMask, val fragments: MutableList<TextRegion>)
    private data class LayoutPlan(val bounds: RectF, val size: Int, val draw: (Canvas) -> Unit)

    suspend fun render(
        page: Bitmap,
        regions: List<TextRegion>,
        textMask: Bitmap,
        config: RenderConfig,
        face: Typeface?,
    ): Result {
        val started = android.os.SystemClock.elapsedRealtime()
        var eraseMs = 0L
        val blocks = mutableListOf<BubbleBlock>()
        for (region in regions.sortedByDescending { it.boxH * it.boxW }) {
            currentCoroutineContext().ensureActive()
            if (abs(region.angle) >= 8f) continue
            val shape = BubbleMask.extract(page, region)?.takeIf { encloses(it, region) }
                ?: BubbleBounds.find(page, region, emptyList())?.let { rect ->
                    val left = ceil(rect.left).toInt()
                    val right = floor(rect.right).toInt()
                    val top = ceil(rect.top).toInt()
                    val bottom = floor(rect.bottom).toInt()
                    if (right - left < 12 || bottom - top < 12) null else {
                        BubbleMask(left, top, right, bottom, Array(bottom - top) { intArrayOf(left, right) })
                            .takeIf { encloses(it, region) }
                    }
                }
            val existing = blocks.firstOrNull {
                it.fragments.first().direction == region.direction &&
                    (containsCenter(it.shape, region) || (shape != null && sameBubble(it.shape, shape)))
            }
            if (existing == null) {
                if (shape != null) blocks += BubbleBlock(shape, mutableListOf(region))
            } else {
                existing.fragments += region
                if (shape != null && shape.area > existing.shape.area && existing.fragments.all { containsCenter(shape, it) }) {
                    existing.shape = shape
                }
            }
        }
        // A fragment without its own valid outline can still be inside an established bubble.
        for (region in regions) {
            if (blocks.any { region in it.fragments }) continue
            blocks.singleOrNull {
                it.fragments.first().direction == region.direction && containsCenter(it.shape, region)
            }?.fragments?.add(region)
        }
        val unmapped = regions.filter { region -> blocks.none { region in it.fragments } }
        if (unmapped.isNotEmpty()) coverage(regions, unmapped, "unassigned_petal")
        val output = page.copy(Bitmap.Config.ARGB_8888, true)
        try {
            val canvas = Canvas(output)
            val occupied = mutableListOf<RectF>()
            val fontSizes = mutableListOf<Int>()
            var usedArea = 0L
            var availableArea = 0L
            for (block in blocks) {
                currentCoroutineContext().ensureActive()
                val plan = plan(block, page, config, face)
                if (plan == null) {
                    coverage(regions, block.fragments, "layout_failed")
                    continue
                }
                if (occupied.any { RectF.intersects(it, plan.bounds) }) {
                    coverage(regions, block.fragments, "overlap")
                    continue
                }
                if (regions.any { it !in block.fragments && RectF.intersects(plan.bounds, RectF(it.x0, it.y0, it.x1, it.y1)) }) {
                    coverage(regions, block.fragments, "overlap")
                    continue
                }
                if (block.fragments.any { !encloses(block.shape, it) }) {
                    coverage(regions, block.fragments, "unassigned_petal")
                    continue
                }
                val eraseStarted = android.os.SystemClock.elapsedRealtime()
                val erasures = BubblePatch.prepare(page, textMask, block.shape, block.fragments)
                erasures?.applyTo(output)
                eraseMs += android.os.SystemClock.elapsedRealtime() - eraseStarted
                if (erasures == null) {
                    coverage(regions, block.fragments, "erase_unavailable")
                    continue
                }
                plan.draw(canvas)
                coverage(regions, block.fragments, "placed")
                occupied += plan.bounds
                fontSizes += plan.size
                usedArea += (plan.bounds.width() * plan.bounds.height()).toLong()
                availableArea += block.shape.area
            }
            android.util.Log.i(
                "ManyuBubbleLayout",
                "regions=${regions.size} candidates=${blocks.size} placed=${occupied.size} " +
                    "fontPx=${fontSizes.joinToString(",")} usedPx=$usedArea availablePx=$availableArea",
            )
            return Result(output, eraseMs, android.os.SystemClock.elapsedRealtime() - started - eraseMs)
        } catch (error: Throwable) {
            output.recycle()
            throw error
        }
    }

    private fun coverage(source: List<TextRegion>, members: List<TextRegion>, reason: String) {
        android.util.Log.i(
            "ManyuBubbleLayout", "petals=${members.joinToString(",") { source.indexOf(it).toString() }} reason=$reason",
        )
    }

    private fun plan(block: BubbleBlock, page: Bitmap, cfg: RenderConfig, face: Typeface?): LayoutPlan? {
        val mask = block.shape
        val vertical = when (cfg.orientation) {
            TextOrientation.AUTO -> block.fragments.first().direction == "v"
            TextOrientation.VERTICAL -> true
            TextOrientation.HORIZONTAL -> false
        }
        val ordered = if (vertical) block.fragments.sortedByDescending { it.cx } else block.fragments.sortedBy { it.cy }
        val text = ordered.joinToString("") { it.translatedText.trim() }
            .replace(Regex("['’]([?!？！])['’]"), "$1").trim()
        if (text.isEmpty()) return null
        val sourceSizes = ordered.flatMap { it.lines }.map { line ->
            val xs = line.quad.map { it.x }
            val ys = line.quad.map { it.y }
            if (vertical) xs.max() - xs.min() else ys.max() - ys.min()
        }.filter { it >= 5 }.sorted()
        val sourceSize = sourceSizes.getOrNull(sourceSizes.size / 2) ?: return null
        val maxSize = minOf(cfg.fontSizeMax, (sourceSize * 1.08f).roundToInt())
        val minSize = maxOf(cfg.fontSizeMin, (sourceSize * 0.47f).roundToInt())
        val background = BubblePatch.background(page, mask, block.fragments) ?: return null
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

    private fun sameBubble(first: BubbleMask, second: BubbleMask): Boolean {
        if (abs(first.top - second.top) > minOf(first.height, second.height) * .19f ||
            abs(first.bottom - second.bottom) > minOf(first.height, second.height) * .19f
        ) return false
        val overlap = (maxOf(first.top, second.top) until minOf(first.bottom, second.bottom)).sumOf { y ->
            val a = first.spanAt(y)!!
            val b = second.spanAt(y)!!
            (minOf(a[1], b[1]) - maxOf(a[0], b[0])).coerceAtLeast(0)
        }
        return overlap >= minOf(first.area, second.area) * .8
    }

    private const val NO_LINE_START = "、。，．：；！？!?)]）〕】｝」』》〉…‥ー"
}
