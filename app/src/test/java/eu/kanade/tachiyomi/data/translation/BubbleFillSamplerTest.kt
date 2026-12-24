package eu.kanade.tachiyomi.data.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleFillSamplerTest {

    /** Mirrors TranslationOverlayView.contrastInk() luminance rule (> 0.35 -> dark ink, else white ink). */
    private fun needsWhiteInk(fill: Int): Boolean {
        fun channel(c: Int): Float {
            val s = c / 255f
            return if (s <= 0.03928f) s / 12.92f else ((s + 0.055f) / 1.055f).let { it * it * it }
        }
        val luminance = 0.2126f * channel(BubbleFillSampler.red(fill)) +
            0.7152f * channel(BubbleFillSampler.green(fill)) +
            0.0722f * channel(BubbleFillSampler.blue(fill))
        return luminance <= 0.35f
    }

    @Test
    fun `pure dark background returns dark fill instead of zero and pairs with white ink`() {
        val nearBlack = BubbleFillSampler.rgb(15, 15, 15)
        val fill = BubbleFillSampler.pick(List(24) { nearBlack })
        assertNotEquals(0, fill)
        assertEquals(nearBlack, fill)
        assertTrue(needsWhiteInk(fill))

        val pureBlack = BubbleFillSampler.rgb(0, 0, 0)
        val blackFill = BubbleFillSampler.pick(List(24) { pureBlack })
        assertNotEquals(0, blackFill)
        assertEquals(pureBlack, blackFill)
        assertTrue(needsWhiteInk(blackFill))
    }

    @Test
    fun `dark background with white text strokes stays dark and is not biased to white`() {
        val darkBg = BubbleFillSampler.rgb(18, 18, 20)
        val whiteText = BubbleFillSampler.rgb(250, 250, 250)
        val samples = List(18) { darkBg } + List(6) { whiteText }

        val fill = BubbleFillSampler.pick(samples)
        assertNotEquals(0, fill)
        assertEquals(darkBg, fill)
        assertTrue(needsWhiteInk(fill))

        // Dark background with white text plus anti-aliased gray edges
        val aaGray = BubbleFillSampler.rgb(95, 95, 95)
        val aaSamples = List(13) { darkBg } + List(4) { aaGray } + List(7) { whiteText }
        val aaFill = BubbleFillSampler.pick(aaSamples)
        assertEquals(darkBg, aaFill)
        assertTrue(needsWhiteInk(aaFill))
    }

    @Test
    fun `light paper and colored bubbles preserve existing median behavior`() {
        val paper = BubbleFillSampler.rgb(248, 248, 246)
        val blackInk = BubbleFillSampler.rgb(12, 12, 12)
        val paperSamples = List(14) { paper } + List(10) { blackInk }

        val paperFill = BubbleFillSampler.pick(paperSamples)
        assertEquals(paper, paperFill)
        assertTrue(!needsWhiteInk(paperFill))

        val cream = BubbleFillSampler.rgb(210, 198, 175)
        val creamSamples = List(18) { cream } + List(6) { blackInk }
        assertEquals(cream, BubbleFillSampler.pick(creamSamples))
    }

    @Test
    fun `white narration box over gray screentone stays paper white instead of gray`() {
        val paper = BubbleFillSampler.rgb(252, 252, 252)
        val screentoneGray = BubbleFillSampler.rgb(150, 150, 150)
        val aaGray = BubbleFillSampler.rgb(95, 95, 95)
        val blackInk = BubbleFillSampler.rgb(15, 15, 15)
        val samples = List(8) { paper } + List(8) { screentoneGray } + List(2) { aaGray } + List(6) { blackInk }

        val fill = BubbleFillSampler.pick(samples)
        assertEquals(paper, fill)
        assertTrue(!needsWhiteInk(fill))

        // Narrow dense white box on gray screentone where only ~27% of bright pixels are white
        val narrowSamples = List(7) { paper } + List(16) { screentoneGray } + List(3) { aaGray } + List(10) { blackInk }
        val narrowFill = BubbleFillSampler.pick(narrowSamples)
        assertEquals(paper, narrowFill)
        assertTrue(!needsWhiteInk(narrowFill))
    }

    @Test
    fun `too few samples still returns zero fallback`() {
        val darkBg = BubbleFillSampler.rgb(15, 15, 15)
        assertEquals(0, BubbleFillSampler.pick(emptyList()))
        assertEquals(0, BubbleFillSampler.pick(List(9) { darkBg }))
    }
}
