package li.joye.yakuyomi.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.roundToInt

/** Finds usable space inside a visibly enclosed, flat-colored bubble; uncertain regions keep their OCR bounds. */
internal object BubbleBounds {
    fun find(page: Bitmap, region: TextRegion, others: List<TextRegion>): RectF? {
        val box = RectF(region.x0, region.y0, region.x1, region.y1)
        if (abs(region.angle) >= 4 || box.width() < 12f || box.height() < 12f) return null
        val centerX = box.centerX()
        val centerY = box.centerY()
        val samples = listOf(
            pixel(page, box.left + 2, box.top + 2),
            pixel(page, box.right - 2, box.top + 2),
            pixel(page, box.left + 2, box.bottom - 2),
            pixel(page, box.right - 2, box.bottom - 2),
            pixel(page, centerX, centerY),
        )
        val background = samples.maxBy { color -> samples.count { distance(color, it) <= 34 } }
        if (samples.count { distance(background, it) <= 34 } < 3) return null

        val limit = maxOf(box.width(), box.height()).roundToInt().coerceIn(16, 220)
        // 某一侧找不到明确边界（贴页边/被其他元素压住）时退回原框该侧，仍由最后的平面校验兜底。
        val left = edge(page, box.left, centerY, -1, 0, background, limit) ?: box.left
        val right = edge(page, box.right, centerY, 1, 0, background, limit) ?: box.right
        val top = edge(page, centerX, box.top, 0, -1, background, limit) ?: box.top
        val bottom = edge(page, centerX, box.bottom, 0, 1, background, limit) ?: box.bottom
        val expanded = RectF(left, top, right, bottom)
        if (expanded.width() < box.width() || expanded.height() < box.height()) return null
        if (others.any { other ->
                other !== region && RectF.intersects(expanded, RectF(other.x0, other.y0, other.x1, other.y1))
            }
        ) return null

        // A corner of the bounding rectangle can be outside an oval. Pick the largest sampled
        // rectangle whose perimeter stays within the same fill, leaving room for the outline.
        for (ratio in listOf(0.94f, 0.86f, 0.78f, 0.70f, 0.62f)) {
            val inner = RectF(expanded).apply {
                inset(width() * (1f - ratio) / 2f, height() * (1f - ratio) / 2f)
            }
            if (inner.width() * inner.height() < box.width() * box.height()) continue
            if (perimeterIsFlat(page, inner, background)) return inner
        }
        return null
    }

    private fun edge(page: Bitmap, x: Float, y: Float, dx: Int, dy: Int, color: Int, limit: Int): Float? {
        for (step in 2..limit step 2) {
            val px = x + step * dx
            val py = y + step * dy
            if (px < 1 || py < 1 || px >= page.width - 1 || py >= page.height - 1) return null
            val mismatch = (-1..1).count { offset ->
                distance(color, pixel(page, px + offset * dy, py + offset * dx)) > 52
            }
            if (mismatch >= 2) return if (dx != 0) px - 2 * dx else py - 2 * dy
        }
        return null
    }

    private fun perimeterIsFlat(page: Bitmap, rect: RectF, color: Int): Boolean = (0..6).all {
        val x = rect.left + rect.width() * it / 6
        val y = rect.top + rect.height() * it / 6
        distance(color, pixel(page, x, rect.top)) < 45 &&
            distance(color, pixel(page, x, rect.bottom)) < 45 &&
            distance(color, pixel(page, rect.left, y)) < 45 &&
            distance(color, pixel(page, rect.right, y)) < 45
    }

    private fun pixel(page: Bitmap, x: Float, y: Float) =
        page.getPixel(x.roundToInt().coerceIn(0, page.width - 1), y.roundToInt().coerceIn(0, page.height - 1))

    private fun distance(a: Int, b: Int) =
        maxOf(abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
}
