package li.joye.yakuyomi.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Conservative vetoes using the existing outlines and paper color. Does not split OCR areas. */
internal object BubbleTopology {
    enum class Bridge { NONE, CONTINUOUS, INTERRUPTED }

    data class Interior(val shape: BubbleMask, val color: Int, val source: RectF)

    fun bridge(page: Bitmap, letters: Bitmap, first: Interior, second: Interior, related: Boolean): Bridge {
        val horizontal = bridgeAlong(page, letters, first, second, related, horizontal = true)
        val vertical = bridgeAlong(page, letters, first, second, related, horizontal = false)
        return when {
            horizontal == Bridge.CONTINUOUS || vertical == Bridge.CONTINUOUS -> Bridge.CONTINUOUS
            horizontal == Bridge.INTERRUPTED || vertical == Bridge.INTERRUPTED -> Bridge.INTERRUPTED
            else -> Bridge.NONE
        }
    }

    private fun bridgeAlong(
        page: Bitmap, letters: Bitmap, first: Interior, second: Interior, related: Boolean, horizontal: Boolean,
    ): Bridge {
        fun start(shape: BubbleMask) = if (horizontal) shape.left else shape.top
        fun end(shape: BubbleMask) = if (horizontal) shape.right else shape.bottom
        fun sourceStart(interior: Interior) = if (horizontal) interior.source.left else interior.source.top
        fun sourceEnd(interior: Interior) = if (horizontal) interior.source.right else interior.source.bottom
        val (left, right) = if (sourceStart(first) <= sourceStart(second)) first to second else second to first
        val near = left.shape
        val far = right.shape
        val gap = start(far) - end(near)
        val across = minOf(near.width, near.height, far.width, far.height)
        val maxGap = (across / 2).coerceIn(8, 34)
        if (gap > maxGap || (!related && gap < -3)) return Bridge.NONE
        val lo = if (horizontal) maxOf(near.top, far.top) else maxOf(near.left, far.left)
        val hi = if (horizontal) minOf(near.bottom, far.bottom) else minOf(near.right, far.right)
        if (hi - lo < 7) return Bridge.NONE
        // Overlapping outlines can still share a narrow or masked corridor between the source regions.
        val a = if (gap >= -3) end(near) - 4 else maxOf(ceil(sourceEnd(left)).toInt() + 2, start(far) + 3)
        val b = if (gap >= -3) start(far) + 4 else minOf(floor(sourceStart(right)).toInt() - 2, end(near) - 3)
        if (b - a !in 4..maxGap + 8) return Bridge.NONE
        var supportedLanes = 0
        var clearLanes = 0
        var uncertain = false
        for (lane in lo + 2 until hi - 2) {
            val from = sample(page, a, lane, horizontal)
            val to = sample(page, b, lane, horizontal)
            val validAnchors = inside(near, a, lane, horizontal) && inside(far, b, lane, horizontal) &&
                !ink(letters, a, lane, horizontal) && !ink(letters, b, lane, horizontal) &&
                !ink(letters, a - 2, lane, horizontal) && !ink(letters, b + 2, lane, horizontal) &&
                distance(from, left.color) <= 38 && distance(to, right.color) <= 38 &&
                distance(from, sample(page, a - 2, lane, horizontal)) <= 28 &&
                distance(to, sample(page, b + 2, lane, horizontal)) <= 28
            if (!validAnchors) {
                supportedLanes = 0
                clearLanes = 0
                continue
            }
            supportedLanes++
            if (supportedLanes >= 2) uncertain = true
            var observed = 0
            var continuous = distance(from, to) <= 38
            for (along in a + 1 until b) {
                if (ink(letters, along, lane, horizontal)) continue
                observed++
                val pixel = sample(page, along, lane, horizontal)
                if (minOf(distance(pixel, from), distance(pixel, to)) > 33) continuous = false
            }
            clearLanes = if (continuous && observed >= (b - a) / 2) clearLanes + 1 else 0
            if (clearLanes >= 2) return Bridge.CONTINUOUS
        }
        return if (uncertain) Bridge.INTERRUPTED else Bridge.NONE
    }

    private fun ink(mask: Bitmap, along: Int, across: Int, horizontal: Boolean): Boolean =
        Color.red(sample(mask, along, across, horizontal)) > 127

    fun crosses(page: Bitmap, letters: Bitmap, region: TextRegion, background: Int): Boolean {
        val source = RectF(region.x0, region.y0, region.x1, region.y1)
        return barrier(page, letters, source, background, horizontal = true) ||
            barrier(page, letters, source, background, horizontal = false)
    }

    private fun barrier(
        page: Bitmap, letters: Bitmap, source: RectF, background: Int, horizontal: Boolean,
    ): Boolean {
        val axisLimit = if (horizontal) page.width else page.height
        val crossLimit = if (horizontal) page.height else page.width
        val lo = floor(if (horizontal) source.left else source.top).toInt().coerceIn(0, axisLimit)
        val hi = ceil(if (horizontal) source.right else source.bottom).toInt().coerceIn(lo, axisLimit)
        val crossLo = floor(if (horizontal) source.top else source.left).toInt().coerceIn(0, crossLimit)
        val crossHi = ceil(if (horizontal) source.bottom else source.right).toInt().coerceIn(crossLo, crossLimit)
        val flank = ((hi - lo) / 6).coerceIn(10, 40)
        if (hi - lo < 2 * flank + 6 || crossHi - crossLo < 10) return false
        // Three columns of evidence on a flank distinguish an interior from a single light pixel.
        val crossStep = ((crossHi - crossLo) / 9).coerceAtLeast(1)
        fun profile(along: Int): Int {
            var contrasting = 0
            var similar = 0
            for (across in crossLo + 1 until crossHi - 1 step crossStep) {
                if (ink(letters, along, across, horizontal)) continue
                val delta = distance(sample(page, along, across, horizontal), background)
                if (delta <= 38) similar++
                if (delta >= 62) contrasting++
            }
            val count = contrasting + similar
            return when {
                count < 4 -> 0
                contrasting * 5 >= count * 4 -> -1
                similar * 4 >= count * 3 -> 1
                else -> 0
            }
        }
        val profile = IntArray(hi - lo) { profile(lo + it) }
        return (flank until profile.size - flank - 1).any { i ->
            profile[i] == -1 && profile[i + 1] == -1 &&
                (i - flank until i).count { profile[it] == 1 } >= 3 &&
                (i + 2..i + flank).count { profile[it] == 1 } >= 3
        }
    }

    private fun inside(shape: BubbleMask, along: Int, across: Int, horizontal: Boolean): Boolean {
        val (x, y) = if (horizontal) along to across else across to along
        val span = shape.spanAt(y) ?: return false
        return x in span[0] until span[1]
    }

    private fun sample(bitmap: Bitmap, along: Int, across: Int, horizontal: Boolean): Int {
        val (x, y) = if (horizontal) along to across else across to along
        return bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
    }

    private fun distance(a: Int, b: Int) =
        maxOf(abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
}
