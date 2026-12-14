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
}
