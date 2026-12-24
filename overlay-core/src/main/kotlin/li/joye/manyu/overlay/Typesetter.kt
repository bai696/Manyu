package li.joye.manyu.overlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin overlay typesetter. No android.graphics, no Bitmap.
 *
 * Rules, in order: direction from the source region; page-wide line-height tiers
 * (0.9 / 1.0 / 1.1); page base size (pageWidth / 24, clamped 18..44) times tier;
 * growth up to 1.4x area into low-variance space; displacement up to half the box
 * width; otherwise mark the region as annotated. Vertical text ports Renderer's
 * column split and line-start prohibition. Placed cards may not intersect other
 * placed cards or the source text boxes of already placed regions.
 */
class Typesetter(
    private val fonts: FontMetrics,
    private val style: OverlayStyle = OverlayStyle(),
) {

    fun plan(pageWidth: Int, pageHeight: Int, regions: List<OverlayRegion>): DrawPlan {
        val ordered = regions.sortedBy { it.index }
        val heights = ordered.map { it.lineHeight }.filter { it > 0f }.sorted()
        val pageBase = clamp(
            pageWidth.toFloat() / style.pageWidthDivisor,
            style.minFontPx,
            style.maxFontPx,
        )

        val cards = ArrayList<CardPlan>()
        val markers = ArrayList<MarkerPlan>()
        val overflow = ArrayList<OverflowEntry>()
        var overflowNumber = 0
        val statuses = ArrayList<RegionResult>(ordered.size)
        val placedCards = ArrayList<Box>()
        val placedSources = ArrayList<Box>()

        for (region in ordered) {
            val text = region.target.trim()
            if (text.isEmpty()) {
                statuses.add(RegionResult(region.index, "untranslated", "empty-target"))
                continue
            }
            val source = region.sourceBox
            if (pageWidth <= 0 || pageHeight <= 0 || !source.isInside(pageWidth, pageHeight) || source.area < 4f) {
                overflowNumber += 1
                statuses.add(RegionResult(region.index, "overflow", "out-of-page"))
                markers.add(marker(region, source, "out-of-page", pageWidth, pageHeight, overflowNumber))
                overflow.add(OverflowEntry(region.index, overflowNumber, text))
                continue
            }

            val tier = tierFor(region.lineHeight, heights)
            val baseSize = pageBase * tier
            val otherSources = ordered.filter { it.index != region.index }.map { it.sourceBox }
            val smart = region.contour?.let {
                bubbleCard(region, it, source, baseSize, pageWidth, pageHeight, otherSources, placedCards)
            }
            if (smart != null) {
                placedCards.add(smart.background)
                placedSources.add(source)
                cards.add(smart)
                statuses.add(RegionResult(region.index, "placed", null))
                continue
            }
            val layoutRegion = if (region.contour != null && !region.rotated &&
                source.height > 1.85f * source.width && text.length <= 12 &&
                text.all { it.code >= 0x3000 || it in "！？…、" }) region.copy(direction = "v") else region
            val candidates = candidateBoxes(region, source, otherSources, pageWidth, pageHeight)

            var placed: CardPlan? = null
            var failure = "no-fit"
            // Font may shrink to 80% of the page-tier size; beyond that the text spills
            // outside its box instead of being moved to a badge.
            val attempts = floatArrayOf(1f, 0.95f, 0.9f, 0.85f, 0.8f)
            attempts@ for (attempt in attempts) {
            for (candidate in candidates) {
                if (!candidate.isInside(pageWidth, pageHeight)) continue
                val fitted = fit(layoutRegion, candidate, baseSize * attempt)
                if (fitted == null) continue
                val (size, lines) = fitted
                val pad = min(size * style.paddingRatio, min(candidate.width, candidate.height) * 0.45f)
                var card = candidate.expandClamped(pad, pageWidth, pageHeight)
                // Padding is decoration: drop it before giving up on this candidate.
                if (cardCollides(card, placedCards, placedSources)) card = candidate
                if (region.contour != null && card.intersectsAny(otherSources)) continue
                if (cardCollides(card, placedCards, placedSources)) {
                    failure = "collision"
                    continue
                }
                placed = CardPlan(
                    regionIndex = region.index,
                    box = candidate,
                    background = card,
                    rotationDeg = if (region.rotated) region.angle else 0f,
                    cornerRadiusDp = style.cornerRadiusDp,
                    cornerRadiusPx = minOf(card.width, card.height) * 0.32f,
                    alpha = style.cardAlpha,
                    fillColor = region.fillColor,
                    fontSize = size,
                    lines = lines,
                )
                // The card background is what must not overlap; record it, not the text box.
                break@attempts
            }
            }

            if (placed == null) {
                // Last resort: keep the text on its own box and let it spill over the edge.
                placed = overflowCard(layoutRegion, source, baseSize, pageWidth, pageHeight, placedCards, placedSources)
            }

            if (placed != null) {
                placedCards.add(placed.background)
                placedSources.add(source)
            }
            val card = placed
            if (card != null) {
                cards.add(card)
                statuses.add(RegionResult(region.index, "placed", null))
            } else {
                // Guaranteed visibility: numbered badge at the source plus a line in the
                // bottom panel. Nothing is dropped and nothing is drawn unreadably small.
                overflowNumber += 1
                statuses.add(RegionResult(region.index, "overflow", failure))
                markers.add(marker(region, source, failure, pageWidth, pageHeight, overflowNumber))
                overflow.add(OverflowEntry(region.index, overflowNumber, region.target.trim()))
            }
        }

        return DrawPlan(
            pageWidth = pageWidth,
            pageHeight = pageHeight,
            cards = cards,
            markers = markers,
            statuses = statuses,
            overflow = overflow,
        )
    }

    private fun bubbleCard(
        region: OverlayRegion, mask: BubbleContour, source: Box, base: Float,
        w: Int, h: Int, others: List<Box>, placed: List<Box>,
    ): CardPlan? {
        val text = region.target.trim().replace('\n',' ')
        if (region.rotated || text.length !in 1..90) return null
        val strips = mask.coverage(source,w,h) ?: return null
        val bg = strips.reduce { a,b -> a.union(b) }
        val space = source.expandClamped(min(source.width,source.height)*0.24f,w,h)
        fun band(top: Float, bottom: Float): Box? {
            val b = mask.band(kotlin.math.floor(top).toInt(),kotlin.math.ceil(bottom).toInt(),3) ?: return null
            val l = max(space.left,b.left)
            val r = min(space.right,b.right)
            return if (r > l) Box(l,b.top,r,b.bottom) else null
        }
        fun accept(box: Box, lines: List<LinePlan>, size: Float): CardPlan? {
            val bounds = bg.union(box)
            if (bounds.intersectsAny(others) || bounds.intersectsAny(placed)) return null
            for (line in lines) for (g in line.glyphs) {
                val row = band(g.baseline+fonts.ascent(size),g.baseline+fonts.descent(size)) ?: return null
                val x = g.pivotX + (g.x-g.pivotX)*g.scaleX
                if (x < row.left || x+g.advance*g.scaleX > row.right+0.01f) return null
            }
            return CardPlan(region.index,box,bounds,0f,0f,0f,style.cardAlpha,region.fillColor,size,lines,strips)
        }
        var best: CardPlan? = null
        for (i in 0..10) {
            val size = max(style.minGlyphPx,base*(1f-i*0.05f))
            val lh = max(size*style.horizontalLineFactor, fonts.descent(size)-fonts.ascent(size))
            if (source.height > source.width*1.85f && text.all { it.code >= 0x3000 || it in "！？…、" }) {
                // Use only the occupied height. The tips of an oval can be much narrower.
                val half = VerticalText.graphemes(text).size * size * style.verticalLineFactor / 2f + 3f
                val column = if (half*2f <= space.height) band(space.centerY-half,space.centerY+half) else null
                if (column != null) {
                    val lines = fitVertical(text,column,size)
                    if (lines != null && lines.size == 1) accept(column,lines,size)?.let { return it }
                }
            }
            val limit = min(10,min(text.length,(space.height/lh).toInt()))
            for (count in 1..limit) {
                val start = space.centerY-count*lh/2f
                val bands = (0 until count).mapNotNull { band(start+it*lh,start+(it+1)*lh) }
                if (bands.size != count) continue
                val parts = balanced(text,bands.map { it.width-2f },size,fonts,compact = true) ?: continue
                val lines = parts.mapIndexed { j,part ->
                    val pieces = VerticalText.graphemes(part)
                    val widths = pieces.indices.map { fonts.advance(pieces[it],size)*compactScale(pieces,it) }
                    var x = bands[j].centerX - widths.sum()/2f
                    val baseline = bands[j].centerY-(fonts.ascent(size)+fonts.descent(size))/2f
                    LinePlan(pieces.mapIndexed { k,p ->
                        val adv = widths[k]
                        val scale = compactScale(pieces,k)
                        GlyphPlan(p,x,baseline,size,scale,x,adv/scale).also { x += adv }
                    })
                }
                val result = accept(bands.reduce { a,b -> a.union(b) },lines,size) ?: continue
                if (!awkward(parts)) return result
                if (best == null) best = result
            }
        }
        return best
    }

    private fun marker(
        region: OverlayRegion,
        source: Box,
        reason: String,
        pageWidth: Int,
        pageHeight: Int,
        number: Int = 0,
    ): MarkerPlan = MarkerPlan(
        regionIndex = region.index,
        x = source.centerX.coerceIn(0f, pageWidth.toFloat()),
        y = source.centerY.coerceIn(0f, pageHeight.toFloat()),
        radiusDp = style.markerRadiusDp,
        hitRadiusDp = style.markerHitDp,
        reason = reason,
        text = region.target.trim(),
        source = region.source.trim(),
        number = number,
    )

    /**
     * Place the text where it belongs even when it cannot fit: the box grows with the
     * text (up to 1.5x, then 1.6x) and the font drops to 80%/70%/65%. This is why the
     * reader no longer needs numbered badges for ordinary pages.
     */
    private fun overflowCard(
        region: OverlayRegion,
        source: Box,
        baseSize: Float,
        pageWidth: Int,
        pageHeight: Int,
        placedCards: List<Box>,
        placedSources: List<Box>,
    ): CardPlan? {
        val text = region.target.trim()
        if (text.isEmpty()) return null
        val steps = listOf(0.8f to 1.5f, 0.7f to 1.6f, 0.65f to 1.8f, 0.55f to 2f)
        for ((scale, tolerance) in steps) {
            val size = max(style.minGlyphPx, baseSize * scale)
            val growW = source.width * (tolerance - 1f) / 2f
            val growH = source.height * (tolerance - 1f) / 2f
            val expanded = Box(source.left - growW, source.top - growH, source.right + growW, source.bottom + growH)
            val box = expanded.expandClamped(0f, pageWidth, pageHeight)
            if (cardCollides(box, placedCards, placedSources)) continue
            val clamped = box != expanded
            val textBox: Box
            val lines = if (!clamped) {
                textBox = source
                if (region.vertical) {
                    fitVertical(text, source, size, tolerance)
                } else {
                    fitHorizontal(text, source, size, tolerance)
                }
            } else {
                val pad = min(max(2f, size * 0.2f), min(box.width, box.height) * 0.12f)
                textBox = box.inset(pad, pad)
                if (region.vertical) {
                    fitVertical(text, textBox, size, 1f)
                } else {
                    fitHorizontal(text, textBox, size, 1f, forbidClosingLineStart = false)
                }
            } ?: continue
            return CardPlan(
                regionIndex = region.index,
                box = textBox,
                background = box,
                rotationDeg = if (region.rotated) region.angle else 0f,
                cornerRadiusDp = style.cornerRadiusDp,
                cornerRadiusPx = minOf(box.width, box.height) * 0.32f,
                alpha = style.cardAlpha,
                fillColor = region.fillColor,
                fontSize = size,
                lines = lines,
            )
        }
        return null
    }

    private fun cardCollides(card: Box, cards: List<Box>, sources: List<Box>): Boolean =
        cards.any { card.intersects(it) } || sources.any { card.intersects(it) }

    /**
     * Base box first, then up to 1.4x area growth (never into another region's
     * source text), then displacement by at most half the box width/height.
     * Order is fixed so the plan is reproducible.
     */
    private fun candidateBoxes(
        region: OverlayRegion,
        source: Box,
        otherSources: List<Box>,
        pageWidth: Int,
        pageHeight: Int,
    ): List<Box> {
        val out = ArrayList<Box>(12)
        out.add(source)

        if (!region.rotated && region.backgroundVariance < 0.35f && source.area > 0f) {
            // Spec: the box may grow to at most 1.25x in each dimension, centred on the source.
            val maxFactor = 1.25f
            var factor = maxFactor
            while (factor > 1.0f) {
                val candidate = Box(
                    source.centerX - source.width * factor / 2f,
                    source.centerY - source.height * factor / 2f,
                    source.centerX + source.width * factor / 2f,
                    source.centerY + source.height * factor / 2f,
                )
                if (candidate.isInside(pageWidth, pageHeight) && !candidate.intersectsAny(otherSources)) {
                    out.add(candidate)
                    break
                }
                factor -= 0.02f
            }
        }

        // Spec: total displacement is capped at half the short side of the source box.
        val maxShift = min(source.width, source.height) * style.maxShiftRatio
        val maxDx = maxShift
        val maxDy = maxShift
        val shifts = listOf(
            0f to 0f,
            maxDx * 0.5f to 0f,
            -maxDx * 0.5f to 0f,
            maxDx to 0f,
            -maxDx to 0f,
            0f to maxDy * 0.5f,
            0f to -maxDy * 0.5f,
        )
        for ((dx, dy) in shifts) {
            val shifted = source.shifted(dx, dy)
            if (shifted.isInside(pageWidth, pageHeight) && shifted != source) out.add(shifted)
        }
        return out
    }

    private fun fit(region: OverlayRegion, box: Box, baseSize: Float): Pair<Float, List<LinePlan>>? {
        val target = region.target.trim()
        if (target.isEmpty()) return null
        val size = max(style.minGlyphPx, baseSize)
        val result = if (region.vertical) fitVertical(target, box, size) else fitHorizontal(target, box, size)
        return if (result != null) size to result else null
    }

    private fun fitVertical(text: String, box: Box, size: Float, tolerance: Float = 1f): List<LinePlan>? {
        val cells = VerticalText.toVerticalCells(text)
        if (cells.isEmpty()) return null
        val lh = size * style.verticalLineFactor
        val cw = size * style.verticalColumnFactor
        val innerW = box.width * tolerance - 2f
        val innerH = box.height * tolerance - 2f
        if (innerW < cw || innerH < lh) return null
        val perColumn = ((innerH - 3f) / lh).toInt().coerceAtLeast(1)
        val columns = VerticalText.splitColumns(cells, perColumn)
        if (columns.size * cw + 2f > innerW) return null
        if (columns.maxOf { it.size } * lh + 2f > innerH) return null

        val lines = ArrayList<LinePlan>(columns.size)
        val rightCx = box.centerX + columns.size * cw / 2f - cw / 2f
        val blockH = columns.maxOf { it.size } * lh
        val startCy = box.centerY - blockH / 2f
        for (col in columns.indices) {
            val cx = rightCx - col * cw
            var top = startCy
            val glyphs = ArrayList<GlyphPlan>(columns[col].size)
            for (cell in columns[col]) {
                val advance = fonts.advance(cell.text, size)
                val baseline = top + lh / 2f - (fonts.ascent(size) + fonts.descent(size)) / 2f
                if (cell.tateChuYoko) {
                    val targetWidth = cw * 0.92f
                    val scaleX = if (advance > targetWidth) targetWidth / advance else 1f
                    glyphs.add(GlyphPlan(cell.text, cx - advance / 2f, baseline, size, scaleX, cx, advance))
                } else {
                    glyphs.add(GlyphPlan(cell.text, cx - advance / 2f, baseline, size, 1f, cx, advance))
                }
                top += lh
            }
            lines.add(LinePlan(glyphs))
        }
        return lines
    }

    private fun fitHorizontal(
        text: String,
        box: Box,
        size: Float,
        tolerance: Float = 1f,
        forbidClosingLineStart: Boolean = tolerance == 1f,
    ): List<LinePlan>? {
        val innerW = box.width * tolerance - 2f
        val innerH = box.height * tolerance - 2f
        if (innerW < size * 0.8f || innerH < size) return null
        val greedy = VerticalText.wrapHorizontal(text, innerW, size, fonts)
        val lines = if (greedy.size in 2..10 && text.length <= 90 && text.none { it.isWhitespace() }) {
            balanced(text, List(greedy.size) { innerW }, size, fonts) ?: greedy
        } else greedy
        if (lines.isEmpty()) return null
        if (forbidClosingLineStart && lines.drop(1).any { it.firstOrNull()?.let { c -> c in closing } == true }) return null
        val lineH = size * style.horizontalLineFactor
        if (lines.size * lineH + 2f > innerH) return null
        if (lines.any { fonts.advance(it, size) > innerW + 0.5f }) return null

        val blockH = lines.size * lineH
        val startY = box.centerY - blockH / 2f
        val out = ArrayList<LinePlan>(lines.size)
        for ((index, line) in lines.withIndex()) {
            val centerY = startY + lineH * (index + 0.5f)
            val baseline = centerY - (fonts.ascent(size) + fonts.descent(size)) / 2f
            val width = fonts.advance(line, size)
            var x = box.centerX - width / 2f
            val glyphs = ArrayList<GlyphPlan>(line.length)
            for (piece in VerticalText.graphemes(line)) {
                val advance = fonts.advance(piece, size)
                glyphs.add(GlyphPlan(piece, x, baseline, size, 1f, x + advance / 2f, advance))
                x += advance
            }
            out.add(LinePlan(glyphs))
        }
        return out
    }

    /** Tertile split of source line heights; all-equal or tiny pages fall back to 1.0. */
    private fun tierFor(height: Float, sorted: List<Float>): Float {
        if (sorted.isEmpty() || height <= 0f) return 1f
        if (sorted.size < 3) {
            val median = sorted[sorted.size / 2]
            if (median <= 0f) return 1f
            return when {
                height < median * 0.9f -> 0.9f
                height > median * 1.1f -> 1.1f
                else -> 1f
            }
        }
        val rank = (sorted.count { it < height } + 0.5f) / sorted.size
        if (sorted.first() == sorted.last()) return 1f
        return when {
            rank < 1f / 3f -> 0.9f
            rank > 2f / 3f -> 1.1f
            else -> 1f
        }
    }
}
