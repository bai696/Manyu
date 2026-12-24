package eu.kanade.tachiyomi.data.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class MarkupLabel(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
)

internal data class MarkupItem(
    val id: Int,
    val box: FloatArray,
    val label: MarkupLabel,
    val colorArgb: Int,
    val leaderFromX: Float,
    val leaderFromY: Float,
    val leaderToX: Float,
    val leaderToY: Float,
    val drawLeader: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MarkupItem) return false
        return id == other.id &&
            box.contentEquals(other.box) &&
            label == other.label &&
            colorArgb == other.colorArgb &&
            leaderFromX == other.leaderFromX &&
            leaderFromY == other.leaderFromY &&
            leaderToX == other.leaderToX &&
            leaderToY == other.leaderToY &&
            drawLeader == other.drawLeader
    }

    override fun hashCode(): Int {
        var result = id
        result = 31 * result + box.contentHashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + colorArgb
        result = 31 * result + leaderFromX.hashCode()
        result = 31 * result + leaderFromY.hashCode()
        result = 31 * result + leaderToX.hashCode()
        result = 31 * result + leaderToY.hashCode()
        result = 31 * result + drawLeader.hashCode()
        return result
    }
}

internal data class MarkupPlan(
    val sendW: Int,
    val sendH: Int,
    val scale: Float,
    val strokeWidth: Float,
    val fontSize: Float,
    val items: List<MarkupItem>,
)

internal object DirectVisionMarkup {
    const val DEFAULT_MAX_LONG_EDGE = 2048
    const val MAX_JPEG_BYTES = 6_000_000

    private const val COLOR_RED = 0xFFE52521.toInt()
    private const val COLOR_BLUE = 0xFF1A73E8.toInt()
    private const val COLOR_GREEN = 0xFF137333.toInt()
    private const val BADGE_BG = 0xFFFFEB3B.toInt()
    private const val BADGE_BORDER = 0xFF111111.toInt()
    private const val BADGE_TEXT = 0xFF000000.toInt()

    private val palette = intArrayOf(COLOR_RED, COLOR_BLUE, COLOR_GREEN)

    fun planMarkup(
        pageW: Int,
        pageH: Int,
        regions: List<DetectedBox>,
        maxLongEdge: Int = DEFAULT_MAX_LONG_EDGE,
    ): MarkupPlan {
        require(pageW > 0 && pageH > 0) { "Invalid page dimensions: ${pageW}x$pageH" }
        val longEdge = max(pageW, pageH)
        val scale = if (longEdge > maxLongEdge && maxLongEdge > 0) {
            maxLongEdge.toFloat() / longEdge.toFloat()
        } else {
            1f
        }
        val sendW = max(1, (pageW * scale).roundToInt())
        val sendH = max(1, (pageH * scale).roundToInt())
        val shortEdge = min(sendW, sendH).toFloat()

        val strokeWidth = (shortEdge * 0.0028f).coerceIn(1.8f, 3.5f)
        val fontSize = (shortEdge * 0.022f).coerceIn(18f, 28f)
        val outset = (shortEdge * 0.004f).coerceIn(2f, 6f)
        val gap = max(2f, strokeWidth)

        val scaledBoxes = regions.map { r ->
            floatArrayOf(
                (r.box[0] * scale - outset).coerceIn(0f, sendW.toFloat()),
                (r.box[1] * scale - outset).coerceIn(0f, sendH.toFloat()),
                (r.box[2] * scale + outset).coerceIn(0f, sendW.toFloat()),
                (r.box[3] * scale + outset).coerceIn(0f, sendH.toFloat()),
            )
        }

        val assignedColors = IntArray(regions.size)
        for (i in regions.indices) {
            val boxI = scaledBoxes[i]
            val cxI = (boxI[0] + boxI[2]) * 0.5f
            val cyI = (boxI[1] + boxI[3]) * 0.5f
            var nearestPrev = -1
            var nearestDist = Float.POSITIVE_INFINITY
            for (j in 0 until i) {
                val boxJ = scaledBoxes[j]
                val dist = hypot(
                    cxI - (boxJ[0] + boxJ[2]) * 0.5f,
                    cyI - (boxJ[1] + boxJ[3]) * 0.5f,
                )
                if (dist < nearestDist) {
                    nearestDist = dist
                    nearestPrev = j
                }
            }
            var chosen = palette[i % palette.size]
            if (nearestPrev >= 0 && assignedColors[nearestPrev] == chosen) {
                chosen = palette[(i + 1) % palette.size]
            }
            assignedColors[i] = chosen
        }

        val placedLabels = mutableListOf<MarkupLabel>()
        val items = ArrayList<MarkupItem>(regions.size)

        for (i in regions.indices) {
            val region = regions[i]
            val box = scaledBoxes[i]
            val digits = region.id.toString().length
            val labelW = (fontSize * (0.68f * digits + 0.65f)).coerceAtLeast(fontSize * 1.25f)
            val labelH = fontSize * 1.30f

            val label = pickBestLabelPosition(
                box = box,
                labelW = labelW,
                labelH = labelH,
                gap = gap,
                sendW = sendW.toFloat(),
                sendH = sendH.toFloat(),
                allBoxes = scaledBoxes,
                placedLabels = placedLabels,
            )
            placedLabels.add(label)

            val labelCx = label.x + label.w * 0.5f
            val labelCy = label.y + label.h * 0.5f
            val targetX = labelCx.coerceIn(box[0], box[2])
            val targetY = labelCy.coerceIn(box[1], box[3])
            val edgeX = targetX.coerceIn(label.x, label.x + label.w)
            val edgeY = targetY.coerceIn(label.y, label.y + label.h)
            val distance = hypot(targetX - edgeX, targetY - edgeY)

            items.add(
                MarkupItem(
                    id = region.id,
                    box = box,
                    label = label,
                    colorArgb = assignedColors[i],
                    leaderFromX = edgeX,
                    leaderFromY = edgeY,
                    leaderToX = targetX,
                    leaderToY = targetY,
                    drawLeader = distance > 4f,
                ),
            )
        }

        return MarkupPlan(
            sendW = sendW,
            sendH = sendH,
            scale = scale,
            strokeWidth = strokeWidth,
            fontSize = fontSize,
            items = items,
        )
    }

    fun renderMarkedJpeg(
        original: Bitmap,
        plan: MarkupPlan,
        quality: Int = 90,
    ): ByteArray {
        val scaled = if (original.width == plan.sendW && original.height == plan.sendH) {
            original.copy(Bitmap.Config.ARGB_8888, true)
        } else {
            val tmp = Bitmap.createScaledBitmap(original, plan.sendW, plan.sendH, true)
            try {
                if (tmp.isMutable && tmp.config == Bitmap.Config.ARGB_8888) {
                    tmp
                } else {
                    tmp.copy(Bitmap.Config.ARGB_8888, true).also {
                        if (tmp !== original) tmp.recycle()
                    }
                }
            } catch (e: Throwable) {
                if (tmp !== original && !tmp.isRecycled) tmp.recycle()
                throw e
            }
        }

        try {
            val canvas = Canvas(scaled)
            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = plan.strokeWidth
            }
            val leaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = max(1.5f, plan.strokeWidth * 0.75f)
            }
            val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = BADGE_BG
            }
            val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.6f
                color = BADGE_BORDER
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = BADGE_TEXT
                textSize = plan.fontSize
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }

            // Draw all thin frames and leaders first so badges always stay cleanly on top.
            for (item in plan.items) {
                boxPaint.color = item.colorArgb
                canvas.drawRect(item.box[0], item.box[1], item.box[2], item.box[3], boxPaint)
                if (item.drawLeader) {
                    leaderPaint.color = item.colorArgb
                    canvas.drawLine(
                        item.leaderFromX,
                        item.leaderFromY,
                        item.leaderToX,
                        item.leaderToY,
                        leaderPaint,
                    )
                }
            }

            val badgeRect = RectF()
            val fm = textPaint.fontMetrics
            val textOffsetY = -(fm.ascent + fm.descent) * 0.5f
            val cornerRadius = plan.fontSize * 0.24f

            for (item in plan.items) {
                val lbl = item.label
                badgeRect.set(lbl.x, lbl.y, lbl.x + lbl.w, lbl.y + lbl.h)
                canvas.drawRoundRect(badgeRect, cornerRadius, cornerRadius, badgeFillPaint)
                canvas.drawRoundRect(badgeRect, cornerRadius, cornerRadius, badgeBorderPaint)
                canvas.drawText(
                    item.id.toString(),
                    badgeRect.centerX(),
                    badgeRect.centerY() + textOffsetY,
                    textPaint,
                )
            }

            val qualities = intArrayOf(quality.coerceIn(70, 95), 85, 76)
            for (q in qualities) {
                val bytes = ByteArrayOutputStream().use { out ->
                    check(scaled.compress(Bitmap.CompressFormat.JPEG, q, out))
                    out.toByteArray()
                }
                if (bytes.size <= MAX_JPEG_BYTES) return bytes
            }
            error("Marked JPEG exceeds $MAX_JPEG_BYTES bytes")
        } finally {
            scaled.recycle()
        }
    }

    private fun pickBestLabelPosition(
        box: FloatArray,
        labelW: Float,
        labelH: Float,
        gap: Float,
        sendW: Float,
        sendH: Float,
        allBoxes: List<FloatArray>,
        placedLabels: List<MarkupLabel>,
    ): MarkupLabel {
        val l = box[0]
        val t = box[1]
        val r = box[2]
        val b = box[3]

        data class Candidate(val x: Float, val y: Float, val insideFallback: Boolean, val preferencePenalty: Float)

        val rawCandidates = listOf(
            // 1. Top-left above box
            Candidate(l, t - labelH - gap, false, 0f),
            // 2. Top-right above box
            Candidate(r - labelW, t - labelH - gap, false, 1f),
            // 3. Left-top beside box
            Candidate(l - labelW - gap, t, false, 2f),
            // 4. Right-top beside box
            Candidate(r + gap, t, false, 3f),
            // 5. Bottom-left below box
            Candidate(l, b + gap, false, 4f),
            // 6. Bottom-right below box
            Candidate(r - labelW, b + gap, false, 5f),
            // 7. Left-bottom beside box
            Candidate(l - labelW - gap, b - labelH, false, 6f),
            // 8. Right-bottom beside box
            Candidate(r + gap, b - labelH, false, 7f),
            // 9. Fallback: inside top-left corner (clamped)
            Candidate(l + 2f, t + 2f, true, 100f),
        )

        var bestLabel = MarkupLabel(
            x = l.coerceIn(0f, max(0f, sendW - labelW)),
            y = t.coerceIn(0f, max(0f, sendH - labelH)),
            w = labelW,
            h = labelH,
        )
        var bestScore = Float.POSITIVE_INFINITY

        for (cand in rawCandidates) {
            val rawOverflow = overflowArea(cand.x, cand.y, labelW, labelH, sendW, sendH)
            val clampedX = cand.x.coerceIn(0f, max(0f, sendW - labelW))
            val clampedY = cand.y.coerceIn(0f, max(0f, sendH - labelH))
            val rect = floatArrayOf(clampedX, clampedY, clampedX + labelW, clampedY + labelH)

            var boxOverlap = 0f
            for (otherBox in allBoxes) {
                boxOverlap += rectOverlapArea(rect, otherBox)
            }
            var labelOverlap = 0f
            for (placed in placedLabels) {
                val pRect = floatArrayOf(placed.x, placed.y, placed.x + placed.w, placed.y + placed.h)
                labelOverlap += rectOverlapArea(rect, pRect)
            }

            val score = rawOverflow * 12f +
                boxOverlap * 10f +
                labelOverlap * 25f +
                (if (cand.insideFallback) 10_000f else 0f) +
                cand.preferencePenalty

            if (score < bestScore) {
                bestScore = score
                bestLabel = MarkupLabel(clampedX, clampedY, labelW, labelH)
            }
        }

        return bestLabel
    }

    private fun overflowArea(x: Float, y: Float, w: Float, h: Float, maxW: Float, maxH: Float): Float {
        val ix0 = max(0f, x)
        val iy0 = max(0f, y)
        val ix1 = min(maxW, x + w)
        val iy1 = min(maxH, y + h)
        val inside = max(0f, ix1 - ix0) * max(0f, iy1 - iy0)
        return max(0f, w * h - inside)
    }

    private fun rectOverlapArea(a: FloatArray, b: FloatArray): Float {
        val ix0 = max(a[0], b[0])
        val iy0 = max(a[1], b[1])
        val ix1 = min(a[2], b[2])
        val iy1 = min(a[3], b[3])
        if (ix1 <= ix0 || iy1 <= iy0) return 0f
        return (ix1 - ix0) * (iy1 - iy0)
    }
}
