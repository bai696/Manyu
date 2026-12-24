package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectVisionMarkupTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `selectRawDetections prefers text classes and keeps uncovered bubbles only`() {
        // 0 = bubble, 1 = text_bubble, 2 = text_free
        val labels = longArrayOf(
            1L, // text_bubble inside bubble #1
            0L, // bubble #1 wrapping text_bubble -> should be suppressed
            0L, // uncovered bubble #2 -> should be kept
            2L, // text_free -> should be kept
            1L, // low-score text_bubble -> dropped
            2L, // tiny noise -> dropped
        )
        val boxes = floatArrayOf(
            120f, 120f, 280f, 260f,
            100f, 100f, 300f, 300f,
            500f, 100f, 700f, 280f,
            40f, 500f, 220f, 700f,
            400f, 400f, 520f, 520f,
            10f, 10f, 15f, 15f,
        )
        val scores = floatArrayOf(0.85f, 0.92f, 0.72f, 0.80f, 0.25f, 0.90f)

        val selected = DirectVisionRegionDetector.selectRawDetections(
            labels = labels,
            boxes = boxes,
            scores = scores,
            pageW = 867,
            pageH = 1920,
        )

        assertEquals(3, selected.size)
        assertTrue(selected.any { it.kind == DirectVisionRegionDetector.KIND_TEXT_BUBBLE && it.box.contentEquals(intArrayOf(120, 120, 280, 260)) })
        assertTrue(selected.any { it.kind == DirectVisionRegionDetector.KIND_TEXT_FREE && it.box.contentEquals(intArrayOf(40, 500, 220, 700)) })
        assertTrue(selected.any { it.kind == DirectVisionRegionDetector.KIND_BUBBLE && it.box.contentEquals(intArrayOf(500, 100, 700, 280)) })
        assertFalse(selected.any { it.box.contentEquals(intArrayOf(100, 100, 300, 300)) })
    }

    @Test
    fun `computeTileSlices tiles tall webtoon strips with overlap and leaves normal pages single`() {
        val normal = DirectVisionRegionDetector.computeTileSlices(867, 1920)
        assertEquals(listOf(0 to 1920), normal)

        val tall = DirectVisionRegionDetector.computeTileSlices(900, 4800)
        assertTrue(tall.size >= 3)
        assertEquals(0, tall.first().first)
        assertEquals(4800, tall.last().second)
        for (i in 1 until tall.size) {
            assertTrue(tall[i].first < tall[i - 1].second, "adjacent tiles must overlap")
            assertTrue(tall[i].second > tall[i - 1].second)
        }
    }

    @Test
    fun `filterAndLimitRegions deduplicates caps at 60 and reindexes in reading order`() {
        val raw = mutableListOf<DetectedBox>()
        // Duplicate seam box (should keep higher-score text_bubble)
        raw.add(DetectedBox(0, intArrayOf(500, 100, 680, 240), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.91f))
        raw.add(DetectedBox(0, intArrayOf(504, 102, 678, 238), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.75f))
        // Bubble wrapping same text -> dropped
        raw.add(DetectedBox(0, intArrayOf(490, 90, 690, 250), DirectVisionRegionDetector.KIND_BUBBLE, 0.95f))
        // Top-left box in same top band -> should come after top-right box in manga reading order
        raw.add(DetectedBox(0, intArrayOf(100, 105, 260, 240), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.88f))
        // Lower band box -> should be #3
        raw.add(DetectedBox(0, intArrayOf(400, 700, 600, 900), DirectVisionRegionDetector.KIND_TEXT_FREE, 0.82f))
        // Tiny noise -> filtered out
        raw.add(DetectedBox(0, intArrayOf(10, 10, 14, 14), DirectVisionRegionDetector.KIND_TEXT_FREE, 0.99f))

        val filtered = DirectVisionRegionDetector.filterAndLimitRegions(raw, pageW = 867, pageH = 1920, maxCount = 60)
        assertEquals(3, filtered.size)
        assertEquals(listOf(1, 2, 3), filtered.map { it.id })
        assertArrayEquals(intArrayOf(500, 100, 680, 240), filtered[0].box)
        assertArrayEquals(intArrayOf(100, 105, 260, 240), filtered[1].box)
        assertArrayEquals(intArrayOf(400, 700, 600, 900), filtered[2].box)

        // Cap at 60 when > 60 non-overlapping boxes exist
        val many = (0 until 75).map { idx ->
            val col = idx % 5
            val row = idx / 5
            DetectedBox(
                id = 0,
                box = intArrayOf(col * 160 + 10, row * 120 + 10, col * 160 + 140, row * 120 + 100),
                kind = DirectVisionRegionDetector.KIND_TEXT_BUBBLE,
                score = 0.5f + (idx % 10) * 0.04f,
            )
        }
        val capped = DirectVisionRegionDetector.filterAndLimitRegions(many, pageW = 900, pageH = 2000, maxCount = 60)
        assertEquals(60, capped.size)
        assertEquals((1..60).toList(), capped.map { it.id })
    }

    @Test
    fun `planMarkup scales long edge clamps labels in bounds and separates neighbor colors`() {
        val regions = listOf(
            DetectedBox(1, intArrayOf(0, 0, 240, 260), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.9f),
            DetectedBox(2, intArrayOf(260, 40, 500, 280), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.88f),
            DetectedBox(3, intArrayOf(1200, 3800, 1490, 4090), DirectVisionRegionDetector.KIND_TEXT_FREE, 0.85f),
        )

        val plan = DirectVisionMarkup.planMarkup(pageW = 1500, pageH = 4096, regions = regions, maxLongEdge = 2048)
        assertEquals(0.5f, plan.scale, 0.001f)
        assertEquals(750, plan.sendW)
        assertEquals(2048, plan.sendH)
        assertEquals(3, plan.items.size)

        // Adjacent regions 1 and 2 must not share identical frame colors
        assertNotEquals(plan.items[0].colorArgb, plan.items[1].colorArgb)

        // Every label stays strictly inside [0, sendW] x [0, sendH]
        for (item in plan.items) {
            val lbl = item.label
            assertTrue(lbl.x >= 0f && lbl.x + lbl.w <= plan.sendW + 0.5f, "label x out of bounds: $lbl")
            assertTrue(lbl.y >= 0f && lbl.y + lbl.h <= plan.sendH + 0.5f, "label y out of bounds: $lbl")
        }

        // Labels for two neighboring boxes must not overlap each other
        val l0 = plan.items[0].label
        val l1 = plan.items[1].label
        val overlapX = minOf(l0.x + l0.w, l1.x + l1.w) - maxOf(l0.x, l1.x)
        val overlapY = minOf(l0.y + l0.h, l1.y + l1.h) - maxOf(l0.y, l1.y)
        assertTrue(overlapX <= 0f || overlapY <= 0f, "adjacent labels should not overlap")
    }

    @Test
    fun `markup prompt omits coordinates includes sfx rule and vendor thinking controls`() {
        val sys = DirectVisionMarkupPrompt.systemPrompt(regionCount = 14, hasMemory = true, visualFacts = true)
        assertTrue(sys.contains("1 到 14"))
        assertTrue(sys.contains("{\"items\":["))
        assertTrue(sys.contains("不要输出坐标"))
        assertTrue(sys.contains("\"zh\""))
        assertTrue(sys.contains("拟声/拟态词"))
        assertTrue(sys.contains("names 数组"))
        assertTrue(sys.contains("facts 数组"))

        val qwenCfg = DirectVisionConfig(
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            apiKey = "sk-test",
            model = "qwen3-vl-plus",
            detectMode = DirectDetectMode.SET_OF_MARK,
            disableThinking = true,
        )
        val req = json.parseToJsonElement(
            DirectVisionMarkupPrompt.buildRequestJson(qwenCfg, "MARKEDJPEG", 14, """{"fixed":{"イヴ":"伊芙"}}"""),
        ).jsonObject
        assertEquals(false, req["enable_thinking"]?.jsonPrimitive?.boolean)
        assertNull(req["thinking"])
        val userContent = req["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        assertEquals(
            "data:image/jpeg;base64,MARKEDJPEG",
            userContent[0].jsonObject["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.content,
        )
        val userText = userContent[1].jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(userText.contains("1..14"))
        assertTrue(userText.contains("伊芙"))
        assertTrue(userText.contains("不要输出 box 坐标"))

        val openAiCfg = qwenCfg.copy(baseUrl = "https://api.openai.com/v1", model = "gpt-4o")
        val openAiReq = json.parseToJsonElement(
            DirectVisionMarkupPrompt.buildRequestJson(openAiCfg, "MARKEDJPEG", 5, null),
        ).jsonObject
        assertNull(openAiReq["enable_thinking"])
        assertNull(openAiReq["thinking"])
    }

    @Test
    fun `markup prompt highlights fixed glossary and differentiates full memory from glossaryOnly`() {
        val cfg = DirectVisionConfig(
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            apiKey = "sk-test",
            model = "qwen3-vl-plus",
            detectMode = DirectDetectMode.SET_OF_MARK,
            disableThinking = true,
        )

        // Full memory mode: system prompt & user reminder both explicitly request names array + fixed glossary
        val fullMemory = """{"visualFacts":true,"fixed":{"イヴ":"伊芙","ワニャ":"鳄喵"},"learned":{"デジモン":"数码兽"},"background":"数码世界冒险"}"""
        val fullReq = json.parseToJsonElement(
            DirectVisionMarkupPrompt.buildRequestJson(cfg, "IMG", 6, fullMemory),
        ).jsonObject
        val fullSys = fullReq["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        val fullUser = fullReq["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray[1].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(fullSys.contains("\"names\":[{\"src\":"))
        assertTrue(fullUser.contains("イヴ => 伊芙"))
        assertTrue(fullUser.contains("ワニャ => 鳄喵"))
        assertTrue(fullUser.contains("デジモン => 数码兽"))
        assertTrue(fullUser.contains("附加 names 数组"))

        // glossaryOnly mode: sends fixed glossary & background prominently without asking for names/facts arrays
        val glossaryOnly = """{"glossaryOnly":true,"visualFacts":false,"fixed":{"イヴ":"伊芙"},"background":"测试背景"}"""
        val glossReq = json.parseToJsonElement(
            DirectVisionMarkupPrompt.buildRequestJson(cfg, "IMG", 6, glossaryOnly),
        ).jsonObject
        val glossSys = glossReq["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        val glossUser = glossReq["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray[1].jsonObject["text"]!!.jsonPrimitive.content
        assertFalse(glossSys.contains("facts 数组"))
        assertTrue(glossSys.contains("固定译名表"))
        assertTrue(glossUser.contains("イヴ => 伊芙"))
        assertTrue(glossUser.contains("测试背景"))
        assertTrue(glossUser.contains("必须严格采用指定译名"))
    }
}
