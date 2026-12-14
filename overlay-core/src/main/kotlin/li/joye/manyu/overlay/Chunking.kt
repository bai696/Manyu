package li.joye.manyu.overlay

import kotlin.math.max
import kotlin.math.min

/** One horizontal slice of a tall page that is fed to the detector. */
data class Chunk(val index: Int, val top: Int, val bottom: Int) {
    val height: Int get() = bottom - top
    val box: Box get() = Box(0f, top.toFloat(), 0f, bottom.toFloat())
}

data class DetectedRegion(
    val quad: Quad,
    val score: Float = 1f,
    val direction: String = "h",
)

/**
 * Pure-geometry half of the tiled detector: chunk planning, coordinate mapping,
 * IoU de-duplication, seam merging and reading order. The native DBNet call is
 * injected by the caller (and is UNVERIFIED on the host).
 */
object Chunking {
    const val DEFAULT_CHUNK_HEIGHT = 1280
    const val DEFAULT_OVERLAP = 96

    fun chunks(
        pageHeight: Int,
        chunkHeight: Int = DEFAULT_CHUNK_HEIGHT,
        overlap: Int = DEFAULT_OVERLAP,
    ): List<Chunk> {
        if (pageHeight <= 0) return emptyList()
        val height = chunkHeight.coerceAtLeast(1)
        val lap = overlap.coerceIn(0, height - 1)
        if (pageHeight <= height) return listOf(Chunk(0, 0, pageHeight))
        val out = ArrayList<Chunk>()
        var top = 0
        var index = 0
        while (true) {
            val bottom = min(top + height, pageHeight)
            out.add(Chunk(index++, top, bottom))
            if (bottom >= pageHeight) break
            top = bottom - lap
        }
        return out
    }

    /** Map chunk-local quads back to whole-page coordinates. */
    fun mapToPage(quad: Quad, chunk: Chunk): Quad = quad.mapY(chunk.top.toFloat())

    /**
     * Greedy NMS-style de-duplication. Quads with IoU >= threshold are merged by
     * taking their union bounds; the higher score survives.
     */
    fun dedupe(regions: List<DetectedRegion>, threshold: Float = 0.5f): List<DetectedRegion> {
        val ordered = regions.sortedWith(
            compareByDescending<DetectedRegion> { it.score }
                .thenBy { it.quad.bounds().top }
                .thenBy { it.quad.bounds().left },
        )
        val kept = ArrayList<DetectedRegion>()
        for (region in ordered) {
            var merged = false
            for (i in kept.indices) {
                if (iou(kept[i].quad, region.quad) >= threshold || containsMostly(kept[i].quad, region.quad)) {
                    val a = kept[i]
                    val union = a.quad.bounds().union(region.quad.bounds())
                    kept[i] = a.copy(quad = boundsQuad(union), score = max(a.score, region.score))
                    merged = true
                    break
                }
            }
            if (!merged) kept.add(region)
        }
        return kept
    }

    /**
     * Merge the two halves of a line that was cut by a chunk seam. A pair is
     * eligible only when it straddles one of [seamYs] and their horizontal spans
     * overlap by more than half of the narrower one.
     */
    fun mergeAcrossSeams(
        regions: List<DetectedRegion>,
        seamYs: List<Int>,
        overlap: Int = DEFAULT_OVERLAP,
        minSpanRatio: Float = 0.5f,
    ): List<DetectedRegion> {
        if (seamYs.isEmpty() || regions.size < 2) return regions
        val list = regions.toMutableList()
        for (seam in seamYs.sorted()) {
            var i = 0
            while (i < list.size) {
                var j = i + 1
                var mergedAny = false
                while (j < list.size) {
                    if (canMergeAtSeam(list[i], list[j], seam, overlap, minSpanRatio)) {
                        val a = list[i]
                        val b = list[j]
                        val union = a.quad.bounds().union(b.quad.bounds())
                        list[i] = a.copy(quad = boundsQuad(union), score = max(a.score, b.score))
                        list.removeAt(j)
                        mergedAny = true
                    } else {
                        j++
                    }
                }
                if (!mergedAny) i++
            }
        }
        return list
    }

    /** True when one box contains at least 90% of the other (containment, not just IoU). */
    private fun containsMostly(a: Quad, b: Quad): Boolean {
        val x = a.bounds()
        val y = b.bounds()
        val interW = min(x.right, y.right) - max(x.left, y.left)
        val interH = min(x.bottom, y.bottom) - max(x.top, y.top)
        if (interW <= 0f || interH <= 0f) return false
        val inter = interW * interH
        val smaller = min(x.area, y.area)
        return smaller > 0f && inter / smaller >= 0.9f
    }

    private fun canMergeAtSeam(
        a: DetectedRegion,
        b: DetectedRegion,
        seam: Int,
        overlap: Int,
        minSpanRatio: Float,
    ): Boolean {
        if (a.direction != b.direction) return false
        val x = a.quad.bounds()
        val y = b.quad.bounds()
        val aEndsAtSeam = x.bottom in (seam - overlap).toFloat()..(seam + overlap).toFloat()
        val bStartsAtSeam = y.top in (seam - overlap).toFloat()..(seam + overlap).toFloat()
        val bEndsAtSeam = y.bottom in (seam - overlap).toFloat()..(seam + overlap).toFloat()
        val aStartsAtSeam = x.top in (seam - overlap).toFloat()..(seam + overlap).toFloat()
        if (!((aEndsAtSeam && bStartsAtSeam) || (bEndsAtSeam && aStartsAtSeam))) return false
        val overlapW = min(x.right, y.right) - max(x.left, y.left)
        val narrower = min(x.width, y.width)
        return narrower > 0f && overlapW / narrower >= minSpanRatio
    }

    /** Horizontal: top-to-bottom, then left-to-right. Vertical: right-to-left, then top-to-bottom. */
    fun readingOrder(regions: List<DetectedRegion>, vertical: Boolean): List<DetectedRegion> =
        if (vertical) {
            regions.sortedWith(
                compareByDescending<DetectedRegion> { bucket(it.quad.bounds().right) }
                    .thenBy { it.quad.bounds().top },
            )
        } else {
            regions.sortedWith(
                compareBy<DetectedRegion> { bucket(it.quad.bounds().top) }
                    .thenBy { it.quad.bounds().left },
            )
        }

    private fun bucket(value: Float): Int = (value / 4f).toInt()

    fun boundsQuad(box: Box): Quad = Quad(
        listOf(
            Pt(box.left, box.top),
            Pt(box.right, box.top),
            Pt(box.right, box.bottom),
            Pt(box.left, box.bottom),
        ),
    )
}
