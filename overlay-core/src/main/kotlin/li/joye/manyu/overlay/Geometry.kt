package li.joye.manyu.overlay

import kotlin.math.max
import kotlin.math.min

data class Pt(val x: Float, val y: Float)

/** Axis-aligned box in page pixels. All layout math is float and deterministic. */
data class Box(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = max(0f, right - left)
    val height: Float get() = max(0f, bottom - top)
    val area: Float get() = width * height
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun intersects(other: Box): Boolean =
        left < other.right - EPS &&
            other.left < right - EPS &&
            top < other.bottom - EPS &&
            other.top < bottom - EPS

    fun intersectsAny(others: List<Box>): Boolean = others.any { intersects(it) }

    fun inset(dx: Float, dy: Float): Box = Box(left + dx, top + dy, right - dx, bottom - dy)

    fun shifted(dx: Float, dy: Float): Box = Box(left + dx, top + dy, right + dx, bottom + dy)

    fun union(other: Box): Box = Box(
        min(left, other.left),
        min(top, other.top),
        max(right, other.right),
        max(bottom, other.bottom),
    )

    fun isInside(pageWidth: Int, pageHeight: Int): Boolean =
        left >= -EPS && top >= -EPS && right <= pageWidth + EPS && bottom <= pageHeight + EPS

    /** Expand by [amount] on each side, then clamp into the page. */
    fun expandClamped(amount: Float, pageWidth: Int, pageHeight: Int): Box = Box(
        (left - amount).coerceAtLeast(0f),
        (top - amount).coerceAtLeast(0f),
        (right + amount).coerceAtMost(pageWidth.toFloat()),
        (bottom + amount).coerceAtMost(pageHeight.toFloat()),
    )

    companion object {
        const val EPS = 0.01f
    }
}

/** Quadrilateral in page pixels, points in clockwise or counter-clockwise order. */
data class Quad(val points: List<Pt>) {
    init {
        require(points.size == 4) { "quad needs 4 points" }
    }

    fun bounds(): Box = Box(
        points.minOf { it.x },
        points.minOf { it.y },
        points.maxOf { it.x },
        points.maxOf { it.y },
    )

    fun shifted(dx: Float, dy: Float): Quad = Quad(points.map { Pt(it.x + dx, it.y + dy) })

    fun mapY(offsetY: Float): Quad = shifted(0f, offsetY)
}

/** Intersection-over-union of two quads, using their bounding boxes. */
fun iou(a: Quad, b: Quad): Float {
    val x = a.bounds()
    val y = b.bounds()
    val interW = min(x.right, y.right) - max(x.left, y.left)
    val interH = min(x.bottom, y.bottom) - max(x.top, y.top)
    if (interW <= 0f || interH <= 0f) return 0f
    val inter = interW * interH
    val union = x.area + y.area - inter
    return if (union <= 0f) 0f else inter / union
}
