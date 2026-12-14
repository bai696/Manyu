package li.joye.yakuyomi.engine

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 气泡内可用区域（按行给 x 区间）。
 *
 * 参考 manga-translator-ui 的 ballon_extractor：以文字框中心为种子，在同色且低梯度区域内泛洪，
 * 得到气泡内部 mask（不依赖 Canny/OpenCV，Android 上用灰度 BFS）。
 * 与矩形框相比，圆角/椭圆气泡能多出 15–30% 可用面积，字号可以明显放大。
 */
class BubbleMask(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    private val spans: Array<IntArray>, // 每行 [x0, x1]，已含 left/top 偏移
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Int by lazy { spans.sumOf { max(0, it[1] - it[0]) } }

    fun spanAt(y: Int): IntArray? = spans.getOrNull(y - top)

    /** 行区间 [y0,y1) 内最窄的可用宽度。 */
    fun minWidthBetween(y0: Int, y1: Int): Int {
        var m = Int.MAX_VALUE
        for (y in max(top, y0) until min(bottom, y1)) {
            val s = spans[y - top]
            if (s[1] > s[0]) m = min(m, s[1] - s[0])
        }
        return if (m == Int.MAX_VALUE) 0 else m
    }

    /** 行区间内的水平中心。 */
    fun centerXBetween(y0: Int, y1: Int): Float {
        var sum = 0.0; var n = 0
        for (y in max(top, y0) until min(bottom, y1)) {
            val s = spans[y - top]
            if (s[1] > s[0]) { sum += (s[0] + s[1]) / 2.0; n++ }
        }
        return if (n == 0) (left + right) / 2f else (sum / n).toFloat()
    }

    companion object {
        private const val MAX_SIDE = 320
        private const val TOLERANCE = 34

        /** 取气泡内区域；失败（形状不成立 / 面积异常）返回 null。 */
        fun extract(page: Bitmap, r: TextRegion): BubbleMask? {
            val pad = (max(r.boxW, r.boxH) * 0.55f).toInt()
            val cx0 = (r.x0.toInt() - pad).coerceAtLeast(0)
            val cy0 = (r.y0.toInt() - pad).coerceAtLeast(0)
            val cx1 = (r.x1.toInt() + pad).coerceAtMost(page.width)
            val cy1 = (r.y1.toInt() + pad).coerceAtMost(page.height)
            val cw = cx1 - cx0; val ch = cy1 - cy0
            if (cw < 20 || ch < 20) return null
            val scale = min(1f, MAX_SIDE.toFloat() / max(cw, ch))
            val w = max(12, (cw * scale).toInt()); val h = max(12, (ch * scale).toInt())
            val gray = IntArray(w * h)
            for (y in 0 until h) {
                val py = cy0 + (y / scale).toInt()
                for (x in 0 until w) {
                    val px = cx0 + (x / scale).toInt()
                    val p = page.getPixel(px.coerceIn(0, page.width - 1), py.coerceIn(0, page.height - 1))
                    gray[y * w + x] = (0.299 * android.graphics.Color.red(p) + 0.587 * android.graphics.Color.green(p) + 0.114 * android.graphics.Color.blue(p)).toInt()
                }
            }
            val centerX = ((r.cx - cx0) * scale).toInt().coerceIn(0, w - 1)
            val centerY = ((r.cy - cy0) * scale).toInt().coerceIn(0, h - 1)
            val radius = (min(r.boxW, r.boxH) * scale * 0.6f).toInt().coerceIn(3, 30)
            val candidates = buildList {
                for (dy in -radius..radius step maxOf(1, radius / 4)) {
                    for (dx in -radius..radius step maxOf(1, radius / 4)) {
                        val x = (centerX + dx).coerceIn(0, w - 1)
                        val y = (centerY + dy).coerceIn(0, h - 1)
                        add(y * w + x)
                    }
                }
            }
            val median = candidates.map { gray[it] }.sorted()[candidates.size / 2]
            val seed = candidates.minBy {
                8 * abs(gray[it] - median) + abs(it % w - centerX) + abs(it / w - centerY)
            }
            val seedX = seed % w
            val seedY = seed / w
            val seedV = gray[seedY * w + seedX]
            val visited = BooleanArray(w * h)
            val q = IntArray(w * h)
            var head = 0; var tail = 0
            val si = seedY * w + seedX
            visited[si] = true; q[tail++] = si
            val maxDist = hypot(r.boxW.toDouble(), r.boxH.toDouble()) * 2.0
            var count = 0
            while (head < tail) {
                val idx = q[head++]
                count++
                val x = idx % w; val y = idx / w
                val g = gray[idx]
                for (d in DIRS) {
                    val nx = x + d[0]; val ny = y + d[1]
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val ni = ny * w + nx
                    if (visited[ni]) continue
                    val nv = gray[ni]
                    if (abs(nv - seedV) > TOLERANCE) continue
                    if (abs(nv - g) > TOLERANCE) continue
                    val dx = (nx / scale + cx0 - r.cx).toDouble()
                    val dy = (ny / scale + cy0 - r.cy).toDouble()
                    if (hypot(dx, dy) > maxDist) continue
                    visited[ni] = true; q[tail++] = ni
                }
            }
            val regionArea = (r.boxW * r.boxH)
            val scaledArea = count / (scale * scale)
            if (scaledArea < regionArea * 1.02) return null
            if (count > w * h * 0.96) return null

            // 每行 x0/x1（真实像素坐标）
            val rows = arrayOfNulls<IntArray>(cy1 - cy0)
            for (y in 0 until h) {
                var minX = Int.MAX_VALUE; var maxX = -1
                for (x in 0 until w) {
                    if (!visited[y * w + x]) continue
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                }
                if (maxX >= minX) {
                    val py = (y / scale).toInt()
                    if (py in rows.indices) rows[py] = intArrayOf(cx0 + (minX / scale).toInt(), cx0 + (maxX / scale).toInt())
                }
            }
            var top = -1; var bottom = -1
            for (y in rows.indices) if (rows[y] != null) { if (top < 0) top = y; bottom = y }
            if (top < 0 || bottom - top < 12) return null
            // 缺行用最近的有效行填充（气泡边缘抗锯齿会有空洞）
            var last: IntArray? = null
            for (y in top..bottom) {
                val cur = rows[y]
                if (cur != null) last = cur else rows[y] = last
            }
            last = null
            for (y in bottom downTo top) {
                val cur = rows[y]
                if (cur != null) last = cur else rows[y] = last
            }
            val out = Array(bottom - top + 1) { y -> rows[top + y] ?: intArrayOf(cx0, cx0) }
            val left = out.minOf { it[0] }
            val right = out.maxOf { it[1] }
            if (right - left < 16) return null
            return BubbleMask(left, cy0 + top, right, cy0 + bottom + 1, out)
        }

        /** 无 mask 时的兜底：按矩形内切椭圆生成排布区（气泡多为椭圆/圆角，宽高利用率仍优于 OCR 窄框）。 */
        fun ellipse(left: Int, top: Int, right: Int, bottom: Int, inset: Float = 0.06f): BubbleMask? {
            val l = (left + (right - left) * inset).toInt()
            val r = (right - (right - left) * inset).toInt()
            val t = (top + (bottom - top) * inset).toInt()
            val b = (bottom - (bottom - top) * inset).toInt()
            if (r - l < 12 || b - t < 12) return null
            val cx = (l + r) / 2.0
            val cy = (t + b) / 2.0
            val rx = (r - l) / 2.0
            val ry = (b - t) / 2.0
            val rows = Array(b - t) { y ->
                val dy = ((t + y + 0.5) - cy) / ry
                val k = kotlin.math.sqrt((1.0 - dy * dy).coerceIn(0.0, 1.0))
                val x0 = (cx - rx * k).toInt().coerceAtLeast(l)
                val x1 = (cx + rx * k).toInt().coerceAtMost(r)
                intArrayOf(x0, x1)
            }
            return BubbleMask(l, t, r, b, rows)
        }

        private val DIRS = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
    }
}
