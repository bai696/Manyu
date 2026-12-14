package li.joye.manyu.overlay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChunkingTest {

    private fun quad(left: Float, top: Float, right: Float, bottom: Float): Quad = Quad(
        listOf(
            Pt(left, top),
            Pt(right, top),
            Pt(right, bottom),
            Pt(left, bottom),
        ),
    )

    @Test
    fun chunksCoverTallPageWithValidOverlap() {
        val chunks = Chunking.chunks(3000, 1280, 96)
        assertEquals(3, chunks.size)
        assertEquals(0, chunks.first().top)
        assertEquals(3000, chunks.last().bottom)
        for (i in 1 until chunks.size) {
            assertTrue(chunks[i - 1].bottom - chunks[i].top >= 96, "overlap must cover the cut")
        }
        chunks.dropLast(1).forEach { chunk ->
            assertTrue(chunk.height in 1024..1536, "cut chunk height " + chunk.height)
        }
        assertTrue(chunks.last().height > 0)
        // Every pixel is covered: sum of heights minus overlaps equals the page.
        val overlapTotal = (1 until chunks.size).sumOf { chunks[it - 1].bottom - chunks[it].top }
        assertEquals(3000, chunks.sumOf { it.height } - overlapTotal)
    }

    @Test
    fun chunkCoordinatesMapBackToPage() {
        val chunk = Chunking.chunks(3000, 1280, 96)[1]
        val local = quad(10f, 100f, 60f, 140f)
        val page = Chunking.mapToPage(local, chunk)
        assertEquals(chunk.top + 100f, page.bounds().top)
        assertEquals(chunk.top + 140f, page.bounds().bottom)
        assertEquals(10f, page.bounds().left)
    }

    @Test
    fun duplicateOverlapMergesByIou() {
        val a = DetectedRegion(quad(100f, 100f, 200f, 160f), score = 0.9f)
        val b = DetectedRegion(quad(104f, 103f, 204f, 163f), score = 0.8f)
        val merged = Chunking.dedupe(listOf(a, b), 0.5f)
        assertEquals(1, merged.size)
        assertEquals(0.9f, merged.single().score)
    }

    @Test
    fun containmentMergesEvenWithLowIou() {
        val big = DetectedRegion(quad(100f, 100f, 300f, 300f), score = 0.9f)
        val small = DetectedRegion(quad(150f, 150f, 200f, 200f), score = 0.5f)
        val merged = Chunking.dedupe(listOf(big, small), 0.5f)
        assertEquals(1, merged.size)
    }

    @Test
    fun separatedRegionsStaySeparate() {
        val a = DetectedRegion(quad(100f, 100f, 200f, 160f))
        val b = DetectedRegion(quad(400f, 100f, 500f, 160f))
        assertEquals(2, Chunking.dedupe(listOf(a, b)).size)
    }

    @Test
    fun lineCutBySeamIsMerged() {
        val top = DetectedRegion(quad(100f, 1200f, 300f, 1284f))
        val bottom = DetectedRegion(quad(100f, 1276f, 300f, 1340f))
        val merged = Chunking.mergeAcrossSeams(listOf(top, bottom), listOf(1280), 96)
        assertEquals(1, merged.size)
        assertEquals(1200f, merged.single().quad.bounds().top)
        assertEquals(1340f, merged.single().quad.bounds().bottom)
    }

    @Test
    fun distinctLinesDoNotMergeAtSeam() {
        val top = DetectedRegion(quad(100f, 1200f, 300f, 1284f))
        val farBelow = DetectedRegion(quad(100f, 1400f, 300f, 1460f))
        assertEquals(2, Chunking.mergeAcrossSeams(listOf(top, farBelow), listOf(1280), 96).size)
    }

    @Test
    fun horizontalReadingOrderIsTopThenLeft() {
        val right = DetectedRegion(quad(300f, 100f, 400f, 150f))
        val left = DetectedRegion(quad(20f, 100f, 120f, 150f))
        val lower = DetectedRegion(quad(20f, 300f, 120f, 350f))
        val ordered = Chunking.readingOrder(listOf(right, lower, left), vertical = false)
        assertEquals(left, ordered[0])
        assertEquals(right, ordered[1])
        assertEquals(lower, ordered[2])
    }

    @Test
    fun verticalReadingOrderIsRightToLeftThenTop() {
        val right = DetectedRegion(quad(500f, 100f, 560f, 300f), direction = "v")
        val left = DetectedRegion(quad(100f, 100f, 160f, 300f), direction = "v")
        val lowerRight = DetectedRegion(quad(500f, 400f, 560f, 600f), direction = "v")
        val ordered = Chunking.readingOrder(listOf(left, lowerRight, right), vertical = true)
        assertEquals(right, ordered[0])
        assertEquals(lowerRight, ordered[1])
        assertEquals(left, ordered[2])
    }
}
