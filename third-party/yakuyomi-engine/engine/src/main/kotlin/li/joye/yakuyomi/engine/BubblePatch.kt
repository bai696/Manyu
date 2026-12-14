package li.joye.yakuyomi.engine

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal object BubblePatch {
    internal class Patch(private val segments: List<Segment>) {
        fun applyTo(bitmap: Bitmap) {
            for (segment in segments) {
                bitmap.setPixels(segment.colors, 0, segment.colors.size, segment.x, segment.y, segment.colors.size, 1)
            }
        }
    }

    internal data class Segment(val x: Int, val y: Int, val colors: IntArray)

    fun background(page: Bitmap, mask: BubbleMask, members: List<TextRegion>): Int? {
        val colors = mutableListOf<Int>()
        for (y in mask.top until mask.bottom step maxOf(2, mask.height / 18)) {
            val span = mask.spanAt(y) ?: continue
            for (k in 2..8) {
                val x = span[0] + (span[1] - span[0]) * k / 10
                if (x !in 0 until page.width || members.any { x.toFloat() in it.x0..it.x1 && y.toFloat() in it.y0..it.y1 }) continue
                colors += page.getPixel(x, y)
            }
        }
        if (colors.size < 8) return null
        val channels = listOf(Color::red, Color::green, Color::blue).map { channel ->
            colors.map(channel).sorted()
        }
        val median = Color.rgb(channels[0][colors.size / 2], channels[1][colors.size / 2], channels[2][colors.size / 2])
        if (colors.count { delta(it, median) <= 34 } < colors.size * .79f) return null
        return median
    }

    fun prepare(page: Bitmap, letters: Bitmap, shape: BubbleMask, members: List<TextRegion>): Patch? {
        val reference = background(page, shape, members) ?: return null
        val segments = mutableListOf<Segment>()
        for (member in members) {
            var edited = 0
            val lineBounds = member.lines.map { line ->
                val xs = line.quad.map { it.x }
                val ys = line.quad.map { it.y }
                android.graphics.RectF(xs.min() - 1, ys.min() - 1, xs.max() + 1, ys.max() + 1)
            }
            fun isInk(x: Int, y: Int): Boolean =
                letter(letters, x, y) ||
                    (delta(page.getPixel(x, y), reference) > 48 && lineBounds.any { it.contains(x.toFloat(), y.toFloat()) })
            val x0 = (floor(member.x0).toInt() - 3).coerceAtLeast(0)
            val x1 = (ceil(member.x1).toInt() + 4).coerceAtMost(page.width)
            val y0 = (floor(member.y0).toInt() - 3).coerceAtLeast(1)
            val y1 = (ceil(member.y1).toInt() + 4).coerceAtMost(page.height - 1)
            for (y in y0 until y1) {
                val span = shape.spanAt(y) ?: continue
                val left = maxOf(x0, span[0] + 2, 1)
                val right = minOf(x1, span[1] - 2, page.width - 1)
                var x = left
                while (x < right) {
                    if (!isInk(x, y)) {
                        x++
                        continue
                    }
                    val first = x++
                    while (x < right && isInk(x, y)) x++
                    val before = nearby(page, letters, first - 1, y, -1, span, reference)
                    val after = nearby(page, letters, x, y, 1, span, reference)
                    val colors = IntArray(x - first) { offset ->
                        interpolate(before, after, (offset + 1f) / (x - first + 1f))
                    }
                    segments += Segment(first, y, colors)
                    edited += colors.size
                }
            }
            if (edited == 0) return null
        }
        return Patch(segments)
    }

    private fun letter(mask: Bitmap, x: Int, y: Int): Boolean =
        Color.red(mask.getPixel(x, y)) > 127 ||
            Color.red(mask.getPixel(x - 1, y)) > 127 || Color.red(mask.getPixel(x + 1, y)) > 127 ||
            Color.red(mask.getPixel(x, y - 1)) > 127 || Color.red(mask.getPixel(x, y + 1)) > 127

    private fun nearby(page: Bitmap, mask: Bitmap, x: Int, y: Int, direction: Int, span: IntArray, reference: Int): Int {
        for (distance in 0..8) {
            val px = x + distance * direction
            if (px <= span[0] || px >= span[1] - 1 || px !in 1 until page.width - 1) break
            val color = page.getPixel(px, y)
            if (!letter(mask, px, y) && delta(color, reference) <= 32) return color
        }
        return reference
    }

    private fun interpolate(a: Int, b: Int, t: Float): Int {
        fun channel(x: Int, y: Int) = (x + (y - x) * t + .5f).toInt()
        return Color.rgb(channel(Color.red(a), Color.red(b)), channel(Color.green(a), Color.green(b)), channel(Color.blue(a), Color.blue(b)))
    }

    private fun delta(a: Int, b: Int) =
        maxOf(abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
}
