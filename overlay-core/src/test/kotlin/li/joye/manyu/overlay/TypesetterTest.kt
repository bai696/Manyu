package li.joye.manyu.overlay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class TypesetterTest {

    private val fonts = object : FontMetrics {
        override fun advance(text: String, size: Float): Float = text.length * size
        override fun ascent(size: Float): Float = -0.88f * size
        override fun descent(size: Float): Float = 0.22f * size
    }

    private val typesetter = Typesetter(fonts)

    private fun region(
        index: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        text: String,
        direction: String = "h",
        angle: Float = 0f,
    ): OverlayRegion {
        val box = Box(left, top, right, bottom)
        val quad = Quad(
            listOf(
                Pt(left, top),
                Pt(right, top),
                Pt(right, bottom),
                Pt(left, bottom),
            ),
        )
        return OverlayRegion(
            index = index,
            quads = listOf(quad),
            direction = direction,
            angle = angle,
            cx = box.centerX,
            cy = box.centerY,
            width = box.width,
            height = box.height,
            source = text,
            target = text,
        )
    }

    @Test
    fun verticalShortSentence() {
        val plan = typesetter.plan(690, 1200, listOf(region(0, 100f, 100f, 140f, 300f, "你好", "v")))
        assertEquals(1, plan.cards.size)
        val glyphs = plan.cards.single().lines.flatMap { it.glyphs }
        assertEquals(2, glyphs.size)
        assertTrue(glyphs[0].baseline < glyphs[1].baseline, "vertical text runs top to bottom")
        assertTrue(abs(glyphs[0].x - glyphs[1].x) < 2f, "one vertical column keeps x")
    }

    @Test
    fun verticalThirtyCharacters() {
        val text = "竖排文字测试".repeat(5)
        assertEquals(30, text.length)
        val plan = typesetter.plan(690, 1400, listOf(region(0, 200f, 100f, 360f, 400f, text, "v")))
        val card = plan.cards.single()
        assertTrue(card.lines.size >= 3, "30 chars need multiple columns: " + card.lines.size)
        assertEquals(30, card.lines.sumOf { it.glyphs.size })
    }

    @Test
    fun horizontalFourCharacters() {
        val plan = typesetter.plan(690, 1000, listOf(region(0, 100f, 100f, 300f, 140f, "你好世界")))
        val card = plan.cards.single()
        assertEquals(1, card.lines.size)
        assertEquals(4, card.lines.single().glyphs.size)
    }

    @Test
    fun horizontalThirtyCharacters() {
        val text = "横排文字测试".repeat(5)
        assertEquals(30, text.length)
        val plan = typesetter.plan(690, 1200, listOf(region(0, 100f, 100f, 400f, 300f, text)))
        val card = plan.cards.single()
        assertTrue(card.lines.size >= 2, "30 chars must wrap")
        assertEquals(30, card.lines.sumOf { it.glyphs.size })
    }

    @Test
    fun extremelyNarrowBoxStillShowsText() {
        val plan = typesetter.plan(690, 1000, listOf(region(0, 100f, 100f, 120f, 160f, "五个汉字测试")))
        val status = plan.statuses.single().status
        assertTrue(status == "placed" || status == "overflow", "text must be visible, got " + status)
        assertTrue(plan.cards.size + plan.overflow.size >= 1)
    }

    @Test
    fun rotatedThirtyDegrees() {
        val plan = typesetter.plan(690, 1000, listOf(region(0, 100f, 100f, 300f, 180f, "旋转文字", angle = 30f)))
        val card = plan.cards.single()
        assertEquals(30f, card.rotationDeg)
    }

    @Test
    fun asciiShortRunBecomesTateChuYoko() {
        val cells = VerticalText.toVerticalCells("AB12")
        assertEquals(1, cells.size)
        assertTrue(cells.single().tateChuYoko)
        assertEquals("AB12", cells.single().text)
        // Longer than MAX_TCY must not stay as one cell; text is preserved.
        val long = VerticalText.toVerticalCells("AB1234")
        assertTrue(long.size > 1)
        assertEquals("AB1234", long.joinToString("") { it.text })
    }

    @Test
    fun emptyTranslationIsUntranslated() {
        val empty = region(0, 100f, 100f, 200f, 200f, "")
        val plan = typesetter.plan(690, 1000, listOf(empty))
        assertEquals("untranslated", plan.statuses.single().status)
        assertTrue(plan.cards.isEmpty())
    }

    @Test
    fun pastPageEdgeGoesToOverflowPanel() {
        val plan = typesetter.plan(690, 1000, listOf(region(0, 700f, 100f, 760f, 160f, "边界外")))
        assertEquals("overflow", plan.statuses.single().status)
        assertEquals("out-of-page", plan.statuses.single().reason)
        assertEquals(1, plan.overflow.single().number)
        assertEquals("边界外", plan.overflow.single().text)
    }

    @Test
    fun threeOverlappingBoxesOnlyOneIsPlaced() {
        val plan = typesetter.plan(
            690,
            1000,
            listOf(
                region(0, 200f, 200f, 300f, 300f, "甲"),
                region(1, 200f, 200f, 300f, 300f, "乙"),
                region(2, 200f, 200f, 300f, 300f, "丙"),
            ),
        )
        // Overlap may push a region to the panel, but no card may balloon.
        val sources = mapOf(0 to 100f * 100f, 1 to 100f * 100f, 2 to 100f * 100f)
        for (card in plan.cards) {
            assertTrue(card.background.area <= sources.getValue(card.regionIndex) * 2.7f, "card stays local")
        }
    }

    @Test
    fun lineHeightTiersProduceThreeSizes() {
        val plan = typesetter.plan(
            690,
            1400,
            listOf(
                region(0, 80f, 100f, 380f, 140f, "小字"),
                region(1, 80f, 300f, 380f, 380f, "中字"),
                region(2, 80f, 600f, 380f, 720f, "大字"),
            ),
        )
        assertEquals(3, plan.cards.size)
        val sizes = plan.cards.associate { it.regionIndex to it.fontSize }
        assertTrue(sizes.getValue(0) < sizes.getValue(1))
        assertTrue(sizes.getValue(1) < sizes.getValue(2))
        assertEquals(0.9f, sizes.getValue(0) / sizes.getValue(1), 0.01f)
        assertEquals(1.1f, sizes.getValue(2) / sizes.getValue(1), 0.01f)
    }

    @Test
    fun overflowRegionGetsNumberedBadge() {
        val plan = typesetter.plan(690, 1000, listOf(region(0, 700f, 100f, 760f, 160f, "标记")))
        val marker = plan.markers.single()
        assertEquals(12f, marker.radiusDp)
        assertEquals(40f, marker.hitRadiusDp)
        assertEquals(1, marker.number)
        assertEquals("标记", marker.text)
    }

    @Test
    fun everySentenceEndsVisible() {
        val plan = typesetter.plan(
            690,
            1200,
            listOf(
                region(0, 60f, 80f, 90f, 120f, "极窄框"),
                region(1, 300f, 300f, 660f, 380f, "一整句很长的中文译文用来测试换行"),
                region(2, 100f, 500f, 200f, 620f, "竖排句子", "v"),
            ),
        )
        assertEquals(3, plan.statuses.size)
        assertTrue(plan.statuses.none { it.status == "untranslated" })
        // Visible either as a card or as a numbered line in the panel.
        assertEquals(3, plan.cards.size + plan.overflow.size)
    }

    @Test
    fun planIsByteDeterministic() {
        val regions = listOf(
            region(2, 300f, 500f, 500f, 620f, "重叠测试文本"),
            region(0, 100f, 100f, 160f, 400f, "竖排文本", "v"),
            region(1, 400f, 100f, 600f, 150f, "横排"),
        )
        val first = typesetter.plan(690, 1200, regions).toJson()
        val second = typesetter.plan(690, 1200, regions).toJson()
        assertEquals(first, second)
    }

    @Test
    fun cardsStayOnTheirOwnSourceBox() {
        val plan = typesetter.plan(
            690,
            1400,
            listOf(
                region(0, 100f, 100f, 300f, 200f, "第一块"),
                region(1, 120f, 180f, 320f, 260f, "第二块"),
                region(2, 90f, 240f, 330f, 340f, "第三块"),
            ),
        )
        val regions = mapOf(
            0 to Box(100f, 100f, 300f, 200f),
            1 to Box(120f, 180f, 320f, 260f),
            2 to Box(90f, 240f, 330f, 340f),
        )
        for (card in plan.cards) {
            val source = regions.getValue(card.regionIndex)
            assertTrue(card.background.width <= source.width * 1.6f + 2f, "width capped at 1.6x")
            assertTrue(card.background.height <= source.height * 1.6f + 2f, "height capped at 1.6x")
            val short = minOf(source.width, source.height)
            val dx = abs(card.box.centerX - source.centerX)
            val dy = abs(card.box.centerY - source.centerY)
            assertTrue(maxOf(dx, dy) <= short * 0.5f + 2f, "shift capped at half the short side")
            assertTrue(card.box.isInside(690, 1400), "card stays on the page")
        }
    }

    @Test
    fun overflowCardNearLeftEdgeKeepsGlyphsInsidePageWithPadding() {
        val pageWidth = 690
        val pageHeight = 1200
        // Narrow box hugging x=0 with text long enough to force overflowCard()
        val leftRegion = region(0, 2f, 200f, 82f, 260f, "这句台词稍微长一点点")
        val plan = typesetter.plan(pageWidth, pageHeight, listOf(leftRegion))

        assertEquals("placed", plan.statuses.single().status)
        val card = plan.cards.single()
        assertTrue(card.background.isInside(pageWidth, pageHeight), "background must stay inside page")
        assertEquals(0f, card.background.left, 0.01f, "expanded left edge should clamp to page left")

        val allGlyphs = card.lines.flatMap { it.glyphs }
        assertEquals(10, allGlyphs.size)
        for (g in allGlyphs) {
            assertTrue(g.x >= card.background.left + 2f, "glyph x=${g.x} must stay inside left padding")
            assertTrue(g.x + g.advance <= card.background.right - 2f, "glyph right must stay inside background")
            assertTrue(g.baseline + fonts.ascent(g.size) >= card.background.top, "glyph top inside background")
            assertTrue(g.baseline + fonts.descent(g.size) <= card.background.bottom, "glyph bottom inside background")
        }
    }

    @Test
    fun overflowCardUnclampedPreservesOriginalCenteredLayout() {
        val pageWidth = 690
        val pageHeight = 1200
        val centeredRegion = region(0, 300f, 400f, 380f, 460f, "这句台词稍微长一点点")
        val plan = typesetter.plan(pageWidth, pageHeight, listOf(centeredRegion))

        assertEquals("placed", plan.statuses.single().status)
        val card = plan.cards.single()
        val source = centeredRegion.sourceBox
        // Unclamped overflowCard keeps box == source and symmetrically expanded background around source
        assertEquals(source, card.box)
        assertEquals(source.centerX, card.background.centerX, 0.01f)
        assertEquals(source.centerY, card.background.centerY, 0.01f)
        assertTrue(card.background.width > source.width + 1f, "must have gone through overflowCard expansion")
        val firstLine = card.lines.first().glyphs
        val lineCenterX = (firstLine.first().x + firstLine.last().x + firstLine.last().advance) / 2f
        assertEquals(source.centerX, lineCenterX, 0.5f)
    }

    @Test
    fun tightlyPackedSmallBubblesShrinkInPlaceWithoutOverflowPanel() {
        val style = OverlayStyle(paddingRatio = 0.18f, minFontScale = 0.48f, horizontalLineFactor = 1.18f)
        val engine = Typesetter(fonts, style)
        val plan = engine.plan(
            720,
            1200,
            listOf(
                region(0, 260f, 300f, 340f, 420f, "那要怎么回到未来"),
                region(1, 185f, 320f, 252f, 410f, "该怎么办才好"),
                region(2, 195f, 422f, 258f, 495f, "都说了啊"),
            ),
        )
        assertEquals(3, plan.cards.size, "all tightly packed bubbles should fit as cards without overflow")
        assertTrue(plan.overflow.isEmpty(), "must not fall back to bottom overflow panel")
        assertTrue(plan.markers.isEmpty(), "must not emit numbered orange markers")
        // Verify no placed card overlaps another placed card
        for (i in plan.cards.indices) {
            for (j in i + 1 until plan.cards.size) {
                assertFalse(
                    plan.cards[i].background.intersects(plan.cards[j].background),
                    "cards $i and $j must not overlap",
                )
            }
        }
    }

    @Test
    fun slightlyGrazedSmallBubbleTrimsEdgeInsteadOfOverflowPanel() {
        val style = OverlayStyle(paddingRatio = 0.18f, minFontScale = 0.48f, horizontalLineFactor = 1.18f)
        val engine = Typesetter(fonts, style)
        // Bottom edge of box 0 grazes top 4px of narrow small box 1
        val plan = engine.plan(
            720,
            1200,
            listOf(
                region(0, 240f, 300f, 350f, 410f, "那要怎么回到未来"),
                region(1, 255f, 406f, 292f, 476f, "都说了啊"),
            ),
        )
        assertEquals(2, plan.cards.size)
        assertTrue(plan.overflow.isEmpty(), "must not emit bottom overflow panel")
        assertTrue(plan.markers.isEmpty(), "must not emit orange badge")
        assertFalse(plan.cards[0].background.intersects(plan.cards[1].background))
    }
}
