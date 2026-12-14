package li.joye.manyu.overlay

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** One OCR region as handed to the overlay layout engine. Coordinates are page pixels. */
data class OverlayRegion(
    val index: Int,
    val quads: List<Quad>,
    val direction: String,
    val angle: Float,
    val cx: Float,
    val cy: Float,
    val width: Float,
    val height: Float,
    val source: String = "",
    val target: String = "",
    /** Standard deviation of the background under the text, supplied by the caller. High values mean artwork. */
    val backgroundVariance: Float = 0f,
    val status: String? = null,
    val reason: String? = null,
    /** Median colour of the bubble interior, sampled by the caller. 0 = unknown. */
    val fillColor: Int = 0,
    /** Bubble interior in page pixels, when the caller could extract it. */
    val bubble: Box? = null,
    val contour: BubbleContour? = null,
) {
    val vertical: Boolean get() = direction == "v"
    val rotated: Boolean get() = abs(angle) > 8f

    val sourceBox: Box
        get() {
            if (quads.isNotEmpty()) return quads.map { it.bounds() }.reduce { a, b -> a.union(b) }
            val halfW = if (width > 0f) width / 2f else 12f
            val halfH = if (height > 0f) height / 2f else 12f
            return Box(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        }

    /** Representative source line height, used for the page-wide size tiers. */
    val lineHeight: Float
        get() {
            val values = quads.map { quad ->
                val b = quad.bounds()
                if (vertical) b.width else b.height
            }.filter { it > 0f }
            if (values.isEmpty()) return if (vertical) width else height
            val sorted = values.sorted()
            return sorted[sorted.size / 2]
        }
}

/** Defaults from section 9 of the plan. Do not re-litigate these in code. */
data class OverlayStyle(
    val cornerRadiusDp: Float = 8f,
    val cardAlpha: Float = 1f,
    val paddingRatio: Float = 0.35f,
    val pageWidthDivisor: Float = 24f,
    val minFontPx: Float = 18f,
    val maxFontPx: Float = 44f,
    val minFontScale: Float = 0.8f,
    val maxExpandArea: Float = 1.4f,
    val maxShiftRatio: Float = 0.5f,
    val rotateThresholdDeg: Float = 8f,
    val markerRadiusDp: Float = 12f,
    val markerHitDp: Float = 40f,
    val horizontalLineFactor: Float = 1.15f,
    val verticalLineFactor: Float = 1.10f,
    val verticalColumnFactor: Float = 1.18f,
    val minGlyphPx: Float = 6f,
)

data class GlyphPlan(
    val text: String,
    /** Left edge before optional horizontal squeeze. */
    val x: Float,
    val baseline: Float,
    val size: Float,
    val scaleX: Float = 1f,
    /** Horizontal squeeze pivot (column centre for tate-chu-yoko). */
    val pivotX: Float = 0f,
    /** Width of the glyph run at [size], before [scaleX]. */
    val advance: Float = 0f,
)

data class LinePlan(val glyphs: List<GlyphPlan>)

data class CardPlan(
    val regionIndex: Int,
    /** Text area, rotated around its own centre by [rotationDeg]. */
    val box: Box,
    /** Padded rounded-rectangle background; this is the draw area used for collision checks. */
    val background: Box,
    val rotationDeg: Float,
    val cornerRadiusDp: Float,
    /** Page-pixel corner radius, derived from the card size so it reads as a bubble. */
    val cornerRadiusPx: Float = 0f,
    val alpha: Float,
    /** Card fill; 0 means "use the default paper colour". */
    val fillColor: Int = 0,
    val fontSize: Float,
    val lines: List<LinePlan>,
    val strips: List<Box> = emptyList(),
)

data class MarkerPlan(
    val regionIndex: Int,
    val x: Float,
    val y: Float,
    val radiusDp: Float,
    val hitRadiusDp: Float,
    val reason: String,
    /** Translation shown when the marker is tapped. */
    val text: String = "",
    /** Original source text, shown under the translation when it differs. */
    val source: String = "",
    /** Non-zero: badge number, also used by the overflow panel. */
    val number: Int = 0,
)

data class RegionResult(val regionIndex: Int, val status: String, val reason: String?)

data class OverflowEntry(val regionIndex: Int, val number: Int, val text: String)

data class DrawPlan(
    val pageWidth: Int,
    val pageHeight: Int,
    val cards: List<CardPlan>,
    val markers: List<MarkerPlan>,
    val statuses: List<RegionResult>,
    /** Sentences that could not be placed at any size; drawn in a bottom panel so none is lost. */
    val overflow: List<OverflowEntry> = emptyList(),
) {
    val placed: Int get() = statuses.count { it.status == "placed" }
    val annotated: Int get() = statuses.count { it.status == "annotated" }
    val untranslated: Int get() = statuses.count { it.status == "untranslated" }

    /** Deterministic JSON: fixed key order, three decimal places, Locale.ROOT. */
    fun toJson(): String {
        val out = StringBuilder(4096)
        out.append("{\n")
        out.append("  \"pageWidth\": ").append(pageWidth).append(",\n")
        out.append("  \"pageHeight\": ").append(pageHeight).append(",\n")
        out.append("  \"cards\": [")
        cards.forEachIndexed { i, card ->
            if (i > 0) out.append(',')
            out.append("\n    {\"regionIndex\": ").append(card.regionIndex)
            out.append(", \"box\": ").append(boxJson(card.box))
            out.append(", \"background\": ").append(boxJson(card.background))
            out.append(", \"rotationDeg\": ").append(num(card.rotationDeg))
            out.append(", \"cornerRadiusDp\": ").append(num(card.cornerRadiusDp))
            out.append(", \"alpha\": ").append(num(card.alpha))
            out.append(", \"fontSize\": ").append(num(card.fontSize))
            out.append(", \"lines\": [")
            card.lines.forEachIndexed { li, line ->
                if (li > 0) out.append(',')
                out.append('[')
                line.glyphs.forEachIndexed { gi, glyph ->
                    if (gi > 0) out.append(',')
                    out.append("{\"text\": \"").append(escape(glyph.text))
                    out.append("\", \"x\": ").append(num(glyph.x))
                    out.append(", \"baseline\": ").append(num(glyph.baseline))
                    out.append(", \"size\": ").append(num(glyph.size))
                    out.append(", \"scaleX\": ").append(num(glyph.scaleX))
                    out.append(", \"pivotX\": ").append(num(glyph.pivotX))
                    out.append(", \"advance\": ").append(num(glyph.advance)).append('}')
                }
                out.append(']')
            }
            out.append("]}")
        }
        if (cards.isNotEmpty()) out.append("\n  ")
        out.append("],\n  \"markers\": [")
        markers.forEachIndexed { i, marker ->
            if (i > 0) out.append(',')
            out.append("\n    {\"regionIndex\": ").append(marker.regionIndex)
            out.append(", \"x\": ").append(num(marker.x))
            out.append(", \"y\": ").append(num(marker.y))
            out.append(", \"radiusDp\": ").append(num(marker.radiusDp))
            out.append(", \"hitRadiusDp\": ").append(num(marker.hitRadiusDp))
            out.append(", \"reason\": \"").append(escape(marker.reason)).append("\"}")
        }
        if (markers.isNotEmpty()) out.append("\n  ")
        out.append("],\n  \"statuses\": [")
        statuses.forEachIndexed { i, status ->
            if (i > 0) out.append(',')
            out.append("\n    {\"regionIndex\": ").append(status.regionIndex)
            out.append(", \"status\": \"").append(escape(status.status))
            out.append("\", \"reason\": ")
            if (status.reason == null) out.append("null") else out.append('"').append(escape(status.reason)).append('"')
            out.append('}')
        }
        if (statuses.isNotEmpty()) out.append("\n  ")
        out.append("]\n}\n")
        return out.toString()
    }

    companion object {
        fun num(value: Float): String =
            if (value == value.toInt().toFloat()) value.toInt().toString()
            else String.format(Locale.ROOT, "%.3f", value)

        fun boxJson(box: Box): String =
            "[" + num(box.left) + ", " + num(box.top) + ", " + num(box.right) + ", " + num(box.bottom) + "]"

        fun escape(text: String): String {
            val out = StringBuilder(text.length + 8)
            for (c in text) {
                when (c) {
                    '\\' -> out.append("\\\\")
                    '"' -> out.append("\\\"")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    else -> if (c.code < 0x20) out.append(String.format(Locale.ROOT, "\\u%04x", c.code)) else out.append(c)
                }
            }
            return out.toString()
        }
    }
}

/** Clamp helper used by both the layout engine and the host renderer. */
fun clamp(value: Float, min: Float, max: Float): Float = if (value < min) min else if (value > max) max else value

fun Float.roundToTenth(): Float = (this * 10f).roundToInt() / 10f
