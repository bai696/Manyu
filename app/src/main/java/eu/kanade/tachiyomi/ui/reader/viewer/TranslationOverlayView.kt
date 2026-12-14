package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import li.joye.manyu.overlay.CardPlan
import li.joye.manyu.overlay.DrawPlan
import li.joye.manyu.overlay.GlyphPlan
import li.joye.manyu.overlay.MarkerPlan
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Draws a [DrawPlan] on top of the original page. It never copies the page bitmap;
 * it only paints text, rounded cards and markers in page coordinates, transformed
 * to view coordinates by [transformProvider].
 */
class TranslationOverlayView(context: Context) : View(context) {

    var plan: DrawPlan? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Returns [scaleX, scaleY, translateX, translateY] mapping page pixels to this view. */
    var transformProvider: ((DrawPlan) -> FloatArray?)? = null

    var onMarkerTap: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val bubblePath = android.graphics.Path()
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    // No outline: the card is filled with the bubble's own colour so it merges into the art.
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(17, 17, 17)
    }
    // Some sentences contain a glyph Noto Sans SC lacks; drawing it with the bundled
    // font produces tofu, so those runs fall back to the platform typeface.
    private val fallbackTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(17, 17, 17)
        typeface = android.graphics.Typeface.DEFAULT
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 176, 32) }
    private val markerInner = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val markerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(60, 40, 0)
        textAlign = Paint.Align.CENTER
    }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 20, 20, 20) }
    private val panelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * resources.displayMetrics.scaledDensity
    }

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        val current = plan ?: return
        val t = transformProvider?.invoke(current)
        if (t != null && t[0] > 0f && t[1] > 0f) {
            canvas.save()
            canvas.translate(t[2], t[3])
            canvas.scale(t[0], t[1])

            for (card in current.cards) drawCard(canvas, card, t[0])

            for (marker in current.markers) drawMarker(canvas, marker, t[0])

            canvas.restore()
        }
        if (current.overflow.isNotEmpty()) drawOverflow(canvas, current)
    }

    /** Sentences that could not be placed are listed here, so none is silently lost. */
    private fun drawOverflow(canvas: Canvas, plan: DrawPlan) {
        val entries = plan.overflow
        if (entries.isEmpty()) return
        val lineH = panelText.textSize * 1.45f
        val maxLines = minOf(entries.size, 6)
        val pad = 10f * density
        val panelH = lineH * maxLines + pad * 2
        val left = pad
        val right = width - pad
        val top = height - panelH - pad
        canvas.drawRoundRect(RectF(left, top, right, top + panelH), 10f * density, 10f * density, panelPaint)
        var y = top + pad + lineH * 0.8f
        for (entry in entries.take(maxLines)) {
            val line = entry.number.toString() + ". " + entry.text
            val fitted = ellipsize(line, right - left - pad * 2)
            canvas.drawText(fitted, left + pad, y, panelText)
            y += lineH
        }
        if (entries.size > maxLines) {
            canvas.drawText("+" + (entries.size - maxLines), right - pad, top + panelH - pad * 0.4f, panelText)
        }
    }

    private fun ellipsize(text: String, maxWidth: Float): String {
        if (panelText.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && panelText.measureText(text, 0, end) > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    private fun drawCard(canvas: Canvas, card: CardPlan, scale: Float) {
        canvas.save()
        if (abs(card.rotationDeg) > 0.01f) {
            canvas.rotate(card.rotationDeg, card.box.centerX, card.box.centerY)
        }
        val bg = card.background
        val radius = if (card.cornerRadiusPx > 0f) card.cornerRadiusPx else card.cornerRadiusDp * density / scale
        val fill = if (card.fillColor != 0) card.fillColor else Color.rgb(252, 250, 246)
        val ink = contrastInk(fill)
        textPaint.color = ink
        fallbackTextPaint.color = ink
        cardPaint.color = Color.argb(
            (card.alpha * 255f).toInt().coerceIn(0, 255),
            Color.red(fill), Color.green(fill), Color.blue(fill),
        )
        if (card.strips.isEmpty()) {
            canvas.drawRoundRect(RectF(bg.left, bg.top, bg.right, bg.bottom), radius, radius, cardPaint)
        } else {
            bubblePath.rewind()
            for (strip in card.strips) {
                bubblePath.addRect(strip.left, strip.top, strip.right, strip.bottom, android.graphics.Path.Direction.CW)
            }
            canvas.drawPath(bubblePath, cardPaint)
        }
        textPaint.typeface = OverlayTypeface.get(context)
        for (line in card.lines) {
            for (glyph in line.glyphs) {
                drawGlyph(canvas, glyph)
            }
        }
        canvas.restore()
    }

    /** Dark bubble fills need light text; the card is nearly opaque, so the fill decides. */
    private fun contrastInk(fill: Int): Int {
        fun channel(c: Int): Float {
            val s = c / 255f
            return if (s <= 0.03928f) s / 12.92f else ((s + 0.055f) / 1.055f).let { it * it * it }
        }
        val luminance = 0.2126f * channel(Color.red(fill)) +
            0.7152f * channel(Color.green(fill)) +
            0.0722f * channel(Color.blue(fill))
        return if (luminance > 0.35f) Color.rgb(17, 17, 17) else Color.WHITE
    }

    private fun drawGlyph(canvas: Canvas, glyph: GlyphPlan) {
        val paint = if (textPaint.hasGlyph(glyph.text)) textPaint else fallbackTextPaint
        paint.textSize = glyph.size
        if (glyph.scaleX != 1f) {
            val save = canvas.save()
            canvas.scale(glyph.scaleX, 1f, glyph.pivotX, 0f)
            canvas.drawText(glyph.text, glyph.x, glyph.baseline, paint)
            canvas.restoreToCount(save)
        } else {
            canvas.drawText(glyph.text, glyph.x, glyph.baseline, paint)
        }
    }

    private fun drawMarker(canvas: Canvas, marker: MarkerPlan, scale: Float) {
        val radius = marker.radiusDp * density / scale
        canvas.drawCircle(marker.x, marker.y, radius, markerPaint)
        if (marker.number > 0) {
            markerText.textSize = radius * 1.25f
            val baseline = marker.y - (markerText.ascent() + markerText.descent()) / 2f
            canvas.drawText(marker.number.toString(), marker.x, baseline, markerText)
        } else {
            canvas.drawCircle(marker.x, marker.y, radius * 0.18f, markerInner)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_DOWN) return false
        val current = plan ?: return false
        val t = transformProvider?.invoke(current) ?: return false
        if (t[0] <= 0f) return false
        val sx = (event.x - t[2]) / t[0]
        val sy = (event.y - t[3]) / t[1]
        val hit = current.markers.firstOrNull { marker ->
            val radius = marker.hitRadiusDp * density / t[0]
            hypot(sx - marker.x, sy - marker.y) <= radius
        } ?: return false
        onMarkerTap?.invoke(hit.regionIndex)
        return true
    }
}

/** One typeface for every overlay; creating it per view leaks tens of MB. */
internal object OverlayTypeface {
    private var typeface: android.graphics.Typeface? = null

    fun get(context: Context): android.graphics.Typeface {
        typeface?.let { return it }
        // The typesetter measures with 'wght' 600. Drawing with the default axis makes
        // glyph advances disagree with the layout, so cards overflow what was promised.
        val assets = context.applicationContext.assets
        val loaded = runCatching {
            android.graphics.Typeface.Builder(assets, "fonts/NotoSansSC.ttf")
                .setFontVariationSettings("'wght' 600")
                .setWeight(600)
                .build()
        }.getOrNull()
            ?: runCatching { android.graphics.Typeface.createFromAsset(assets, "fonts/NotoSansSC.ttf") }.getOrNull()
            ?: android.graphics.Typeface.DEFAULT
        typeface = loaded
        return loaded
    }
}
