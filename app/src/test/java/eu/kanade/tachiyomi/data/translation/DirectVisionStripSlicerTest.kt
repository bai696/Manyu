package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectVisionStripSlicerTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val sampleHash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

    @Test
    fun `isTallStrip ignores regular Japanese manga and plans overlapping slices for tall webtoons`() {
        assertFalse(DirectVisionStripSlicer.isTallStrip(867, 1920))
        assertFalse(DirectVisionStripSlicer.isTallStrip(1200, 1800))
        assertTrue(DirectVisionStripSlicer.isTallStrip(800, 8000))

        val slices = DirectVisionStripSlicer.planStripSlices(800, 8000)
        assertTrue(slices.size >= 5)
        assertEquals(0, slices.first().first)
        assertEquals(8000, slices.last().second)
        for (i in 1 until slices.size) {
            assertTrue(slices[i].first < slices[i - 1].second, "adjacent slices must overlap")
        }
    }

    @Test
    fun `mergeSliceReplies scales coords deduplicates seam bubble favoring unclipped copy and remaps observations`() {
        // 800x4000 raw webtoon downsampled by decode() to 400x2000 (scale = 0.5)
        val slice0 = """
            {
              "groups": [
                {"src": "Sung Jin-Woo arrived!", "zh": "成振宇来了！", "box": [100, 200, 500, 400]},
                {"src": "Wait—", "zh": "等—", "box": [120, 1595, 480, 1600]}
              ],
              "names": [{"src": "Sung Jin-Woo", "zh": "成振宇", "kind": "人物", "evidence": "Sung Jin-Woo → 成振宇"}],
              "observations": [{"subject": "Sung Jin-Woo", "field": "身份", "target": "", "value": "猎人", "quote": "Sung Jin-Woo", "cue": "test", "group": 0, "inferred": false}],
              "partial": false
            }
        """.trimIndent()
        // Slice 1 starts at y0=1340, contains the unclipped full bubble at y=1590..1720 (st=250..380)
        val slice1 = """
            {
              "groups": [
                {"src": "Wait for me, Cha Hae-In!", "zh": "等等我，车海印！", "box": [116, 250, 484, 380]},
                {"src": "Hunters Guild is here.", "zh": "猎人公会来了。", "box": [200, 1200, 600, 1400]}
              ],
              "names": [
                {"src": "Cha Hae-In", "zh": "车海印", "kind": "人物", "evidence": "Cha Hae-In → 车海印"},
                {"src": "Hunters Guild", "zh": "猎人公会", "kind": "组织", "evidence": "Hunters Guild → 猎人公会"}
              ],
              "observations": [{"subject": "Cha Hae-In", "field": "身份", "target": "", "value": "副会长", "quote": "Cha Hae-In", "cue": "test", "group": 0, "inferred": false}],
              "partial": false
            }
        """.trimIndent()

        val mergedStr = DirectVisionStripSlicer.mergeSliceReplies(
            slices = listOf(
                DirectVisionStripSlicer.SliceReply(y0 = 0, rawSliceH = 1600, sliceW = 800, sliceH = 1600, replyJson = slice0),
                DirectVisionStripSlicer.SliceReply(y0 = 1340, rawSliceH = 1600, sliceW = 800, sliceH = 1600, replyJson = slice1),
            ),
            rawW = 800,
            rawH = 4000,
            targetW = 400,
            targetH = 2000,
            imageHash = sampleHash,
            model = "qwen3-vl-plus",
            regionSource = RtDetrComicDetector.SOURCE_ID,
            hasMemory = true,
        )

        val merged = json.parseToJsonElement(mergedStr).jsonObject
        assertEquals(sampleHash, merged["hash"]?.jsonPrimitive?.content)
        assertEquals("${RtDetrComicDetector.SOURCE_ID}:sliced", merged["regionSource"]?.jsonPrimitive?.content)
        assertEquals(1, merged["namesVersion"]?.jsonPrimitive?.int)

        val groups = merged["groups"]!!.jsonArray
        assertEquals(3, groups.size)
        // Group 0: scaled by 0.5
        assertEquals("成振宇来了！", groups[0].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals(listOf(50, 100, 250, 200), groups[0].jsonObject["box"]!!.jsonArray.map { it.jsonPrimitive.int })
        // Group 1: seam duplicate replaced by unclipped fuller translation from slice 1
        assertEquals("等等我，车海印！", groups[1].jsonObject["zh"]?.jsonPrimitive?.content)
        // Group 2: slice 1 second bubble at y0=1340+1200=2540 -> scaled 1270
        assertEquals("猎人公会来了。", groups[2].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals(listOf(100, 1270, 300, 1370), groups[2].jsonObject["box"]!!.jsonArray.map { it.jsonPrimitive.int })

        val names = merged["names"]!!.jsonArray
        assertEquals(3, names.size)
        val obs = merged["observations"]!!.jsonArray
        assertEquals(2, obs.size)
        assertEquals(0, obs[0].jsonObject["group"]?.jsonPrimitive?.int)
        assertEquals(1, obs[1].jsonObject["group"]?.jsonPrimitive?.int)
    }

    @Test
    fun `english Korean proper names with spaces and hyphens are preserved while generic honorifics are rejected`() {
        val regions = listOf(
            DetectedBox(1, intArrayOf(40, 40, 400, 200), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.9f),
        )
        val raw = """
            {
              "items": [
                {
                  "id": 1,
                  "src": "Sung Jin-Woo joined Hunters Guild, Hyung!",
                  "zh": "成振宇加入了猎人公会，哥！",
                  "names": [
                    {"src": "Sung Jin-Woo", "zh": "成振宇", "kind": "人物"},
                    {"src": "Hunters Guild", "zh": "猎人公会", "kind": "组织"},
                    {"src": "Hyung", "zh": "哥", "kind": "人物"}
                  ]
                }
              ]
            }
        """.trimIndent()

        val reply = json.parseToJsonElement(
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = raw,
                detectedRegions = regions,
                w = 800,
                h = 1600,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = """{"visualFacts":true,"fixed":{},"learned":{}}""",
            ),
        ).jsonObject

        val names = reply["names"]!!.jsonArray.map { it.jsonObject["src"]!!.jsonPrimitive.content }
        assertEquals(listOf("Sung Jin-Woo", "Hunters Guild"), names)
    }

    @Test
    fun `japanese default prompt stays untouched while english manhwa hint adds rules and LTR ordering works`() {
        val jpSys = DirectVisionMarkupPrompt.systemPrompt(5, hasMemory = false, visualFacts = false, englishManhwaHint = false)
        assertFalse(jpSys.contains("英译韩漫补充规则"))

        val enSys = DirectVisionMarkupPrompt.systemPrompt(5, hasMemory = false, visualFacts = false, englishManhwaHint = true)
        assertTrue(enSys.contains("英译韩漫补充规则"))
        assertTrue(enSys.contains("Hyung"))
        assertTrue(enSys.contains("WHOOSH"))

        val raw = listOf(
            DetectedBox(0, intArrayOf(500, 100, 700, 240), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.9f),
            DetectedBox(0, intArrayOf(100, 105, 300, 240), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.9f),
        )
        val rtl = DirectVisionRegionDetector.filterAndLimitRegions(raw, 800, 1600, leftToRight = false)
        assertArrayEquals(intArrayOf(500, 100, 700, 240), rtl[0].box)

        val ltr = DirectVisionRegionDetector.filterAndLimitRegions(raw, 800, 1600, leftToRight = true)
        assertArrayEquals(intArrayOf(100, 105, 300, 240), ltr[0].box)

        // minFontPx stays 18f on normal pages and scales cleanly on narrow downsampled webtoons
        assertEquals(18f, ManyuTranslation.visionOverlayStyle(direct = true, pageWidth = 867).minFontPx)
        assertTrue(ManyuTranslation.visionOverlayStyle(direct = true, pageWidth = 200).minFontPx < 10f)
    }

    @Test
    fun `mergeSliceReplies marks partial true when merged bubbles exceed MAX_MERGED_GROUPS`() {
        fun makeSlice(startIdx: Int, count: Int): String {
            val items = (0 until count).joinToString(",") { i ->
                val y = (i * 15).coerceAtMost(1450)
                """{"src":"Line ${startIdx + i}","zh":"台词${startIdx + i}","box":[10,$y,200,${y + 12}]}"""
            }
            return """{"groups":[$items],"names":[{"src":"Jin-Woo","zh":"振宇","kind":"人物","evidence":"Jin-Woo -> 振宇"}],"partial":false}"""
        }

        val mergedStr = DirectVisionStripSlicer.mergeSliceReplies(
            slices = listOf(
                DirectVisionStripSlicer.SliceReply(0, 1600, 800, 1600, makeSlice(0, 100)),
                DirectVisionStripSlicer.SliceReply(1600, 1600, 800, 1600, makeSlice(100, 100)),
            ),
            rawW = 800,
            rawH = 3200,
            targetW = 800,
            targetH = 3200,
            imageHash = sampleHash,
            model = "qwen3-vl-plus",
            regionSource = RtDetrComicDetector.SOURCE_ID,
            hasMemory = true,
        )

        val merged = json.parseToJsonElement(mergedStr).jsonObject
        assertEquals(DirectVisionStripSlicer.MAX_MERGED_GROUPS, merged["groups"]!!.jsonArray.size)
        assertEquals("true", merged["partial"]?.jsonPrimitive?.content)
        assertTrue(merged["names"]!!.jsonArray.isEmpty(), "truncated partial page must not commit partial names")

        // Decode error on any slice forces partial=true even when few bubbles were merged
        val partialOnDecodeErr = json.parseToJsonElement(
            DirectVisionStripSlicer.mergeSliceReplies(
                slices = listOf(DirectVisionStripSlicer.SliceReply(0, 1600, 800, 1600, makeSlice(0, 2))),
                rawW = 800,
                rawH = 3200,
                targetW = 800,
                targetH = 3200,
                imageHash = sampleHash,
                model = OfflineFreeVisionEngine.MODEL_ID,
                regionSource = RtDetrComicDetector.SOURCE_ID,
                hasMemory = false,
                forcePartial = true,
            ),
        ).jsonObject
        assertEquals("true", partialOnDecodeErr["partial"]?.jsonPrimitive?.content)
    }
}
