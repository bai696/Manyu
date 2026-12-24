package li.joye.manyu.overlay

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BubbleContourTest {
    private val fonts = object : FontMetrics {
        override fun advance(text: String, size: Float) = text.length * size
        override fun ascent(size: Float) = -0.8f * size
        override fun descent(size: Float) = 0.2f * size
    }
    private val engine = Typesetter(fonts)
    private val input = OverlayRegion(0, emptyList(), "h", 0f, 150f, 150f, 100f, 100f,
        target = "你怎么在这儿！？", fillColor = -1)
    private val shape = BubbleContour(80, List(140) { y ->
        val d = kotlin.math.abs(y - 70) / 3
        (80+d)..(219-d)
    })

    @Test fun commonSpanAccountsForBothSides() {
        val c = BubbleContour(20, listOf(2..30, 7..40, 4..28))
        assertEquals(Box(7f,20f,29f,23f), c.band(20,23,0))
        assertNull(c.band(19,22,0))
        assertNull(c.band(20,23,1))
    }

    @Test fun punctuationAndPhrasesStayTogether() {
        assertEquals(listOf("你怎么","在这儿！？"), balanced(input.target,listOf(90f,150f),30f,fonts))
        assertNull(balanced("好！！",listOf(40f,40f),20f,fonts))
    }

    @Test fun contourClipsBothInkAndPaper() {
        val card = engine.plan(720,900,listOf(input.copy(contour=shape))).cards.single()
        assertTrue(card.strips.size > 1)
        for (strip in card.strips) for (y in strip.top.toInt() until strip.bottom.toInt()) {
            val span = shape.rows[y - shape.top]
            assertTrue(strip.left >= span.first+2 && strip.right <= span.last-1)
        }
        assertEquals(input.target, card.lines.flatMap { it.glyphs }.joinToString("") { it.text })
        for (glyph in card.lines.flatMap { it.glyphs }) {
            val y0 = kotlin.math.floor(glyph.baseline+fonts.ascent(glyph.size)).toInt()
            val y1 = kotlin.math.ceil(glyph.baseline+fonts.descent(glyph.size)).toInt()
            val row = requireNotNull(shape.band(y0,y1,3))
            assertTrue(glyph.x >= row.left && glyph.x + glyph.advance <= row.right+0.01f)
        }
    }

    @Test fun rejectLeakedAndDisplacedMasks() {
        assertNull(BubbleContour(0,List(700){0..699}).coverage(input.sourceBox,720,900))
        assertNull(shape.copy(top=500).coverage(input.sourceBox,720,900))
        val card = engine.plan(720,900,listOf(input.copy(contour=shape.copy(top=500)))).cards.single()
        assertTrue(card.strips.isEmpty())
    }

    @Test fun narrowBubbleUsesOneColumn() {
        val narrow = input.copy(width=40f,height=180f,target="瓦尼亚！？",
            contour=BubbleContour(35,List(230){115..184}))
        val card = engine.plan(600,900,listOf(narrow)).cards.single()
        val glyphs = card.lines.single().glyphs
        assertTrue(glyphs.zipWithNext().all { (a,b) -> a.baseline < b.baseline })
    }

    @Test fun wideWhiteBubbleErasesTrailingEdgeColumnInsideContour() {
        // Strictly enclosed white bubble spans x=80..245 (1.375x source width), source ends at x=215
        val contour = BubbleContour(90, List(140) { 80..245 })
        val wide = OverlayRegion(
            0, emptyList(), "h", 0f, 155f, 160f, 120f, 100f,
            target = "以这个时代的网络水平很难探测到",
            fillColor = -1,
            contour = contour,
        )
        val card = engine.plan(720, 900, listOf(wide)).cards.single()
        assertTrue(card.strips.isNotEmpty())
        val maxRight = card.strips.maxOf { it.right }
        // Covers past source.right (215) + old 12px limit (227) without leaking outside closed contour
        assertTrue(maxRight > 230f, "expected wider erasure inside closed white contour, got $maxRight")
        assertTrue(maxRight <= 244f, "must stay strictly inside contour border")

        // Open/leaked white background (wide contour > 1.55x source, still < 6x area) stays clamped to source + 12px
        val openBg = BubbleContour(60, List(200) { 40..280 })
        val openCard = engine.plan(720, 900, listOf(wide.copy(contour = openBg))).cards.single()
        assertTrue(openCard.strips.isNotEmpty())
        assertTrue(openCard.strips.maxOf { it.right } <= 228f, "open background must not paint far past source")
    }
}
