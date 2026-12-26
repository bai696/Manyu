package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DirectVisionValidatorTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val sampleHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun `prompt reflects coord mode memory and vendor thinking parameters`() {
        val normPrompt = DirectVisionPrompt.systemPrompt(800, 1280, DirectCoordMode.NORM_1000, false, false)
        assertTrue(normPrompt.contains("(0,0)-(1000,1000)"))
        assertTrue(normPrompt.contains("(1000,1000)"))
        assertFalse(normPrompt.contains("像素"))
        assertFalse(normPrompt.contains("800×1280"))
        assertTrue(normPrompt.contains("宁拆勿合"))
        assertFalse(normPrompt.contains("紧贴文字"))
        assertFalse(normPrompt.contains("多余的气泡空白"))
        assertTrue(normPrompt.contains("振假名/注音"))
        assertTrue(normPrompt.contains("ば"))
        assertTrue(normPrompt.contains("だけ"))
        assertTrue(normPrompt.contains("ずや"))
        assertTrue(normPrompt.contains("不要超出气泡边框"))
        assertTrue(normPrompt.contains("拟声/拟态词"))
        assertTrue(normPrompt.contains("ニコッ"))
        assertTrue(normPrompt.contains("示例1"))
        assertTrue(normPrompt.contains("示例2"))
        assertFalse(normPrompt.contains("names 数组"))

        val normMemPrompt = DirectVisionPrompt.systemPrompt(800, 1280, DirectCoordMode.NORM_1000, true, true)
        assertFalse(normMemPrompt.contains("像素"))
        assertTrue(normMemPrompt.indexOf("画框与筛选硬规则") < normMemPrompt.indexOf("names 数组"))

        val pixelMemPrompt = DirectVisionPrompt.systemPrompt(800, 1280, DirectCoordMode.PIXEL, true, true)
        assertTrue(pixelMemPrompt.contains("800×1280像素"))
        assertTrue(pixelMemPrompt.contains("(800,1280)"))
        assertFalse(pixelMemPrompt.contains("紧贴文字"))
        assertTrue(pixelMemPrompt.contains("振假名/注音"))
        assertTrue(pixelMemPrompt.contains("不要超出气泡边框"))
        assertTrue(pixelMemPrompt.contains("names 数组"))
        assertTrue(pixelMemPrompt.contains("facts 数组"))

        // Aliyun DashScope -> enable_thinking: false
        val qwenCfg = DirectVisionConfig(
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            apiKey = "sk-test",
            model = "qwen3-vl-plus",
            disableThinking = true,
        )
        val qwenReq = json.parseToJsonElement(
            DirectVisionPrompt.buildRequestJson(qwenCfg, "AAAA", 800, 1280, """{"fixed":{"민수":"民秀"}}"""),
        ).jsonObject
        assertEquals(false, qwenReq["enable_thinking"]?.jsonPrimitive?.boolean)
        assertNull(qwenReq["thinking"])
        assertEquals("qwen3-vl-plus", qwenReq["model"]?.jsonPrimitive?.content)
        assertEquals(false, qwenReq["stream"]?.jsonPrimitive?.boolean)
        val userContent = qwenReq["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        assertEquals("image_url", userContent[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals(
            "data:image/jpeg;base64,AAAA",
            userContent[0].jsonObject["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.content,
        )
        assertEquals("text", userContent[1].jsonObject["type"]?.jsonPrimitive?.content)
        val userText = userContent[1].jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
        val memPos = userText.indexOf("민수")
        val reminderPos = userText.indexOf("宁拆勿合")
        assertTrue(memPos >= 0 && reminderPos > memPos, "hard rule reminder should appear after memoryJson")
        assertTrue(userText.contains("拟声/拟态词"))
        assertFalse(userText.contains("紧贴文字"))
        assertTrue(userText.contains("振假名/注音"))
        assertTrue(userText.contains("不漏尾字"))
        assertTrue(userText.contains("不超出气泡边框"))
        assertTrue(userText.contains("(0,0)-(1000,1000)"))

        val pixelReq = json.parseToJsonElement(
            DirectVisionPrompt.buildRequestJson(qwenCfg.copy(coordMode = DirectCoordMode.PIXEL), "AAAA", 800, 1280, null),
        ).jsonObject
        val pixelUserText = pixelReq["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray[1]
            .jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(pixelUserText.contains("(0,0)-(800,1280)"))
        assertTrue(pixelUserText.contains("宁拆勿合"))
        assertFalse(pixelUserText.contains("紧贴文字"))
        assertTrue(pixelUserText.contains("振假名/注音"))
        assertTrue(pixelUserText.contains("不漏尾字"))
        assertTrue(pixelUserText.contains("不超出气泡边框"))

        // Zhipu BigModel -> thinking: {type: "disabled"}
        val glmCfg = qwenCfg.copy(baseUrl = "https://open.bigmodel.cn/api/paas/v4", model = "glm-4.6v")
        val glmReq = json.parseToJsonElement(
            DirectVisionPrompt.buildRequestJson(glmCfg, "AAAA", 800, 1280, null),
        ).jsonObject
        assertNull(glmReq["enable_thinking"])
        assertEquals("disabled", glmReq["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)

        // OpenAI -> omitted automatically even when disableThinking = true
        val openAiCfg = qwenCfg.copy(baseUrl = "https://api.openai.com/v1", model = "gpt-4o")
        val openAiReq = json.parseToJsonElement(
            DirectVisionPrompt.buildRequestJson(openAiCfg, "AAAA", 800, 1280, null),
        ).jsonObject
        assertNull(openAiReq["enable_thinking"])
        assertNull(openAiReq["thinking"])

        // Disabled switch -> omitted for all vendors
        val offReq = json.parseToJsonElement(
            DirectVisionPrompt.buildRequestJson(qwenCfg.copy(disableThinking = false), "AAAA", 800, 1280, null),
        ).jsonObject
        assertNull(offReq["enable_thinking"])
        assertNull(offReq["thinking"])

        // Ping request uses max_tokens=16 and plain text only
        val pingReq = json.parseToJsonElement(DirectVisionPrompt.buildPingRequestJson(glmCfg)).jsonObject
        assertEquals(16, pingReq["max_tokens"]?.jsonPrimitive?.int)
        assertEquals("disabled", pingReq["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun `convertBox handles norm1000 rounding clamping and hard rejections`() {
        val (box1, adj1) = DirectVisionValidator.convertBox(
            doubleArrayOf(125.0, 250.0, 500.0, 750.0),
            800,
            1280,
            DirectCoordMode.NORM_1000,
        )!!
        assertArrayEquals(intArrayOf(100, 320, 400, 960), box1)
        assertFalse(adj1)

        // Slight out-of-bounds (-5..1005) tolerated and clamped with adjusted=true
        val (box2, adj2) = DirectVisionValidator.convertBox(
            doubleArrayOf(-5.0, 0.0, 1005.0, 1000.0),
            1200,
            2400,
            DirectCoordMode.NORM_1000,
        )!!
        assertArrayEquals(intArrayOf(0, 0, 1200, 2400), box2)
        assertTrue(adj2)

        // Clearly pixel coordinates (> 1005) returned in NORM_1000 -> fallback to pixel coordinates with clamping
        val fallback1 = DirectVisionValidator.convertBoxDetailed(
            doubleArrayOf(100.0, 200.0, 1500.0, 600.0),
            1600,
            2400,
            DirectCoordMode.NORM_1000,
        )!!
        assertArrayEquals(intArrayOf(100, 200, 1500, 600), fallback1.box)
        assertTrue(fallback1.adjusted)
        assertTrue(fallback1.pixelFallback)

        val fallback2 = DirectVisionValidator.convertBoxDetailed(
            doubleArrayOf(800.0, 100.0, 950.0, 1402.0),
            1000,
            1400,
            DirectCoordMode.NORM_1000,
        )!!
        assertArrayEquals(intArrayOf(800, 100, 950, 1400), fallback2.box)
        assertTrue(fallback2.adjusted)
        assertTrue(fallback2.pixelFallback)

        // Invalid in BOTH norm1000 and pixel space -> rejected
        assertNull(
            DirectVisionValidator.convertBox(doubleArrayOf(800.0, 100.0, 950.0, 1400.0), 800, 1400, DirectCoordMode.NORM_1000),
        )
        assertNull(
            DirectVisionValidator.convertBox(doubleArrayOf(100.0, 200.0, 1700.0, 600.0), 1600, 2400, DirectCoordMode.NORM_1000),
        )
        assertNull(
            DirectVisionValidator.convertBox(doubleArrayOf(-10.0, 100.0, 500.0, 300.0), 800, 1400, DirectCoordMode.NORM_1000),
        )
        // Inverted coordinates -> rejected
        assertNull(
            DirectVisionValidator.convertBox(doubleArrayOf(500.0, 100.0, 400.0, 200.0), 800, 1280, DirectCoordMode.NORM_1000),
        )
        // Too small (< 4px after scaling) -> rejected
        assertNull(
            DirectVisionValidator.convertBox(doubleArrayOf(100.0, 100.0, 102.0, 200.0), 800, 1280, DirectCoordMode.NORM_1000),
        )
    }

    @Test
    fun `norm1000 buildReplyJson records pixel fallback stats and rejects out-of-image boxes`() {
        val raw = """
            [
              {"src": "正常归一化", "zh": "正常归一化", "box": [100, 100, 500, 200]},
              {"src": "像素回退", "zh": "像素回退", "box": [100, 1050, 750, 1402]},
              {"src": "双越界", "zh": "双越界", "box": [800, 100, 950, 1400]}
            ]
        """.trimIndent()

        var stats: DirectVisionValidator.Stats? = null
        val replyStr = DirectVisionValidator.buildReplyJson(
            rawModelText = raw,
            w = 800,
            h = 1400,
            imageHash = sampleHash,
            model = "qwen3-vl-plus",
            coordMode = DirectCoordMode.NORM_1000,
            memoryJson = null,
            onReport = { stats = it },
        )

        val reply = json.parseToJsonElement(replyStr).jsonObject
        val groups = reply["groups"]!!.jsonArray
        assertEquals(2, groups.size)
        // Group 0: normal 0-1000 scaled to 800x1400
        assertEquals(listOf(80, 140, 400, 280), groups[0].jsonObject["box"]!!.jsonArray.map { it.jsonPrimitive.int })
        // Group 1: fell back to pixel space and clamped y1=1402 -> 1400
        assertEquals(listOf(100, 1050, 750, 1400), groups[1].jsonObject["box"]!!.jsonArray.map { it.jsonPrimitive.int })
        // Group 2: x1=950 > 800+3 -> invalid -> partial=true
        assertEquals(true, reply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(3, stats?.received)
        assertEquals(1, stats?.invalid)
        assertEquals(0, stats?.skipped)
        assertEquals(1, stats?.adjusted)
        assertEquals(1, stats?.pixelFallback)
    }

    @Test
    fun `convertBox handles pixel mode bounds and clamping`() {
        val (box1, adj1) = DirectVisionValidator.convertBox(
            doubleArrayOf(10.0, 20.0, 210.0, 320.0),
            800,
            1200,
            DirectCoordMode.PIXEL,
        )!!
        assertArrayEquals(intArrayOf(10, 20, 210, 320), box1)
        assertFalse(adj1)

        // Within [-3, max+3] clamped
        val (box2, adj2) = DirectVisionValidator.convertBox(
            doubleArrayOf(-2.0, 10.4, 802.0, 1203.0),
            800,
            1200,
            DirectCoordMode.PIXEL,
        )!!
        assertArrayEquals(intArrayOf(0, 10, 800, 1200), box2)
        assertTrue(adj2)

        // Beyond +3 rejected
        assertNull(
            DirectVisionValidator.convertBox(doubleArrayOf(0.0, 0.0, 804.0, 100.0), 800, 1200, DirectCoordMode.PIXEL),
        )
        // Smaller than 4px rejected
        assertNull(
            DirectVisionValidator.convertBox(doubleArrayOf(10.0, 10.0, 13.0, 50.0), 800, 1200, DirectCoordMode.PIXEL),
        )
    }

    @Test
    fun `cleans think blocks fences wrapper objects and deduplicates near boxes`() {
        val dirty = """
            <think>先分析气泡位置，确认顺序...</think>
            好的，下面是翻译结果：
            ```json
            {"groups":[
              {"ko":"안녕!","translation":"你好！","bbox":["100","100","400","250"]},
              {"src":"안녕!","zh":"你好！","box":[101,100,400,250]}
            ]}
            ```
        """.trimIndent()

        var stats: DirectVisionValidator.Stats? = null
        val replyStr = DirectVisionValidator.buildReplyJson(
            rawModelText = dirty,
            w = 800,
            h = 1000,
            imageHash = sampleHash,
            model = "qwen3-vl-plus",
            coordMode = DirectCoordMode.NORM_1000,
            memoryJson = null,
            onReport = { stats = it },
        )

        val reply = json.parseToJsonElement(replyStr).jsonObject
        assertEquals(sampleHash, reply["hash"]?.jsonPrimitive?.content)
        assertEquals("qwen3-vl-plus", reply["model"]?.jsonPrimitive?.content)
        assertEquals(7, reply["pv"]?.jsonPrimitive?.int)
        assertEquals(false, reply["partial"]?.jsonPrimitive?.boolean)
        assertNull(reply["namesVersion"])
        assertNull(reply["names"])
        assertNull(reply["observations"])

        val groups = reply["groups"]!!.jsonArray
        assertEquals(1, groups.size)
        val g0 = groups[0].jsonObject
        assertEquals("안녕!", g0["src"]?.jsonPrimitive?.content)
        assertEquals("你好！", g0["zh"]?.jsonPrimitive?.content)
        assertEquals(listOf(80, 100, 320, 250), g0["box"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(2, stats?.received)
        assertEquals(0, stats?.invalid)
        assertEquals(0, stats?.skipped)
        assertEquals(1, stats?.adjusted)
    }

    @Test
    fun `empty array throws exact blank page message for AutoGpt skip`() {
        val ex = assertThrows(DirectVisionException::class.java) {
            DirectVisionValidator.buildReplyJson("[]", 800, 1200, sampleHash, "qwen3-vl-plus", DirectCoordMode.NORM_1000, null)
        }
        assertEquals("本页没有识别到可译文字", ex.userMessage)
    }

    @Test
    fun `memory mode builds namesVersion names and visual observations matching bridge contract`() {
        val memory = """
            {
              "visualFacts": true,
              "characters": ["민수"],
              "fixed": {"민수": "民秀"},
              "learned": {}
            }
        """.trimIndent()
        val raw = """
            [
              {
                "src": "지훈은 민수의 형이자 남자다.",
                "zh": "智勋是民秀的哥哥，也是男孩子。",
                "box": [100, 100, 500, 300],
                "names": [
                  {"src": "지훈", "zh": "智勋", "kind": "人物"},
                  {"src": "오빠", "zh": "哥哥", "kind": "人物"},
                  {"src": "없는이름", "zh": "无名", "kind": "人物"}
                ],
                "facts": [
                  {
                    "subject": "지훈",
                    "field": "关系",
                    "target": "민수",
                    "value": "哥哥",
                    "quote": "지훈은 민수의 형",
                    "cue": "对白直接介绍关系",
                    "mode": "明示"
                  },
                  {
                    "subject": "지훈",
                    "field": "性别",
                    "value": "男",
                    "quote": "지훈은 민수의 형이자 남자다",
                    "cue": "原文明确写出男性",
                    "mode": "明示"
                  },
                  {
                    "subject": "지훈",
                    "field": "关系",
                    "target": "민수",
                    "value": "哥哥",
                    "quote": "지훈은 민수의 형",
                    "cue": "难道是哥哥？",
                    "mode": "推断"
                  }
                ]
              }
            ]
        """.trimIndent()

        val reply = json.parseToJsonElement(
            DirectVisionValidator.buildReplyJson(
                rawModelText = raw,
                w = 1000,
                h = 1000,
                imageHash = sampleHash,
                model = "glm-4.6v",
                coordMode = DirectCoordMode.NORM_1000,
                memoryJson = memory,
            ),
        ).jsonObject

        assertEquals(1, reply["namesVersion"]?.jsonPrimitive?.int)
        assertEquals(false, reply["partial"]?.jsonPrimitive?.boolean)

        val names = reply["names"]!!.jsonArray
        assertEquals(1, names.size)
        assertEquals("지훈", names[0].jsonObject["src"]?.jsonPrimitive?.content)
        assertEquals("智勋", names[0].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals("人物", names[0].jsonObject["kind"]?.jsonPrimitive?.content)
        assertTrue(names[0].jsonObject["evidence"]?.jsonPrimitive?.content.orEmpty().contains("→"))

        val observations = reply["observations"]!!.jsonArray
        assertEquals(2, observations.size)
        val rel = observations[0].jsonObject
        assertEquals("지훈", rel["subject"]?.jsonPrimitive?.content)
        assertEquals("关系", rel["field"]?.jsonPrimitive?.content)
        assertEquals("민수", rel["target"]?.jsonPrimitive?.content)
        assertEquals("哥哥", rel["value"]?.jsonPrimitive?.content)
        assertEquals(false, rel["inferred"]?.jsonPrimitive?.boolean)
        assertEquals(0, rel["group"]?.jsonPrimitive?.int)

        val gender = observations[1].jsonObject
        assertEquals("性别", gender["field"]?.jsonPrimitive?.content)
        assertEquals("男", gender["value"]?.jsonPrimitive?.content)
        assertEquals("", gender["target"]?.jsonPrimitive?.content)
    }

    @Test
    fun `partial reply clears names and omits observations`() {
        val memory = """{"visualFacts": true, "characters": [], "fixed": {}, "learned": {}}"""
        val raw = """
            [
              {
                "src": "지훈아",
                "zh": "智勋啊",
                "box": [100, 100, 300, 200],
                "names": [{"src": "지훈", "zh": "智勋", "kind": "人物"}]
              },
              {
                "src": "坏坐标",
                "zh": "会被跳过",
                "box": [100, 100, 1500, 200]
              }
            ]
        """.trimIndent()

        val reply = json.parseToJsonElement(
            DirectVisionValidator.buildReplyJson(
                rawModelText = raw,
                w = 1000,
                h = 1000,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                coordMode = DirectCoordMode.NORM_1000,
                memoryJson = memory,
            ),
        ).jsonObject

        assertEquals(true, reply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(1, reply["namesVersion"]?.jsonPrimitive?.int)
        assertEquals(0, reply["names"]!!.jsonArray.size)
        assertNull(reply["observations"])
    }

    @Test
    fun `review warnings detect untranslated foreign text duplicates and overly short translations`() {
        val raw = """
            [
              {"src": "hello world", "zh": "hello world", "box": [10, 10, 200, 80]},
              {"src": "こんにちは", "zh": "你好こんにちは", "box": [10, 100, 200, 180]},
              {"src": "第一句原文", "zh": "这是一段超过九个字的重复译文测试", "box": [10, 200, 200, 280]},
              {"src": "第二句不同原文", "zh": "这是一段超过九个字的重复译文测试", "box": [10, 300, 200, 380]},
              {"src": "这是一段非常非常长超过二十五个字符的漫画原文对白内容测试", "zh": "嗯", "box": [10, 400, 200, 480]}
            ]
        """.trimIndent()

        val reply = json.parseToJsonElement(
            DirectVisionValidator.buildReplyJson(
                rawModelText = raw,
                w = 1000,
                h = 1000,
                imageHash = sampleHash,
                model = "gpt-4o",
                coordMode = DirectCoordMode.PIXEL,
                memoryJson = null,
            ),
        ).jsonObject

        val review = reply["review"]!!.jsonArray.map { it.jsonPrimitive.int }
        assertEquals(listOf(0, 1, 3, 4), review)
    }

    @Test
    fun `oversized reply throws clear error when exceeding 262116 bytes`() {
        val bigText = "测".repeat(480)
        val rows = (0 until 95).joinToString(",") { i ->
            """{"src":"$bigText$i","zh":"$bigText$i","box":[10,${i * 10},200,${i * 10 + 8}]}"""
        }
        val ex = assertThrows(DirectVisionException::class.java) {
            DirectVisionValidator.buildReplyJson(
                rawModelText = "[$rows]",
                w = 1000,
                h = 2000,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                coordMode = DirectCoordMode.PIXEL,
                memoryJson = null,
            )
        }
        assertEquals("译文过长，请使用短页", ex.userMessage)
    }

    @Test
    fun `extractJsonPayload handles single object with bbox and rejects garbage`() {
        val single = """说明文字：{"src":"テスト","zh":"测试","bbox":[100,100,400,300]}"""
        val replyStr = DirectVisionValidator.buildReplyJson(
            rawModelText = single,
            w = 1000,
            h = 1000,
            imageHash = sampleHash,
            model = "qwen3-vl-plus",
            coordMode = DirectCoordMode.NORM_1000,
            memoryJson = null,
        )
        val groups = json.parseToJsonElement(replyStr).jsonObject["groups"] as? JsonArray
        assertNotNull(groups)
        assertEquals(1, groups!!.size)

        val ex = assertThrows(DirectVisionException::class.java) {
            DirectVisionValidator.buildReplyJson("not json at all", 1000, 1000, sampleHash, "m", DirectCoordMode.NORM_1000, null)
        }
        assertEquals("译文不是完整 JSON", ex.userMessage)
    }

    @Test
    fun `visionOverlayStyle uses tight direct padding and adaptive minFontScale`() {
        val defaultStyle = ManyuTranslation.visionOverlayStyle()
        val pcStyle = ManyuTranslation.visionOverlayStyle(direct = false)
        val directStyle = ManyuTranslation.visionOverlayStyle(direct = true)

        assertEquals(0.24f, defaultStyle.paddingRatio)
        assertEquals(0.24f, pcStyle.paddingRatio)
        assertEquals(0.18f, directStyle.paddingRatio)
        assertEquals(0.48f, pcStyle.minFontScale)
        assertEquals(0.48f, directStyle.minFontScale)
        assertEquals(1.18f, pcStyle.horizontalLineFactor)
        assertEquals(1.18f, directStyle.horizontalLineFactor)
    }

    @Test
    fun `buildMarkedReplyJson maps ids filters empty sfx without partial and preserves group index alignment`() {
        val detected = listOf(
            DetectedBox(1, intArrayOf(50, 60, 180, 140), DirectVisionRegionDetector.KIND_TEXT_FREE, 0.72f),
            DetectedBox(2, intArrayOf(520, 120, 810, 420), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.91f),
            DetectedBox(3, intArrayOf(100, 500, 320, 740), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.85f),
            DetectedBox(4, intArrayOf(400, 800, 620, 960), DirectVisionRegionDetector.KIND_BUBBLE, 0.61f),
        )
        val memory = """
            {
              "visualFacts": true,
              "characters": ["민수"],
              "fixed": {"민수": "民秀"},
              "learned": {}
            }
        """.trimIndent()
        val raw = """
            <think>编号 1 是拟声词，置空；编号 2 有明确人物关系；编号 3 忽略；编号 2 重复出现应忽略第二条。</think>
            ```json
            {"items":[
              {"id":1,"src":"ハグハグ","zh":""},
              {"id":2,"src":"지훈은 민수의 형이다.","zh":"智勋是民秀的哥哥。",
               "names":[{"src":"지훈","zh":"智勋","kind":"人物"}],
               "facts":[{"subject":"지훈","field":"关系","target":"민수","value":"哥哥","quote":"지훈은 민수의 형","cue":"对白直接说明","mode":"明示"}]},
              {"id":2,"src":"重复条目","zh":"不应重复保留"},
              {"id":4,"src":"ソレ食べナイノ？","zh":"那个你不吃吗？"}
            ]}
            ```
        """.trimIndent()

        var stats: DirectVisionValidator.MarkedStats? = null
        val replyStr = DirectVisionValidator.buildMarkedReplyJson(
            rawModelText = raw,
            detectedRegions = detected,
            w = 867,
            h = 1920,
            imageHash = sampleHash,
            model = "qwen3-vl-plus",
            regionSource = RtDetrComicDetector.SOURCE_ID,
            memoryJson = memory,
            onReport = { stats = it },
        )

        val reply = json.parseToJsonElement(replyStr).jsonObject
        assertEquals(sampleHash, reply["hash"]?.jsonPrimitive?.content)
        assertEquals("qwen3-vl-plus", reply["model"]?.jsonPrimitive?.content)
        assertEquals(1, reply["markVersion"]?.jsonPrimitive?.int)
        assertEquals(RtDetrComicDetector.SOURCE_ID, reply["regionSource"]?.jsonPrimitive?.content)
        assertEquals(false, reply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(1, reply["namesVersion"]?.jsonPrimitive?.int)

        val groups = reply["groups"]!!.jsonArray
        assertEquals(2, groups.size)
        // Filtered id=1 must not shift group index: id=2 becomes groups[0]
        assertEquals("智勋是民秀的哥哥。", groups[0].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals(listOf(520, 120, 810, 420), groups[0].jsonObject["box"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals("那个你不吃吗？", groups[1].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals(listOf(400, 800, 620, 960), groups[1].jsonObject["box"]!!.jsonArray.map { it.jsonPrimitive.int })

        val observations = reply["observations"]!!.jsonArray
        assertEquals(1, observations.size)
        assertEquals(0, observations[0].jsonObject["group"]?.jsonPrimitive?.int)

        assertEquals(4, stats?.received)
        assertEquals(2, stats?.kept)
        assertEquals(1, stats?.filteredEmpty)
        assertEquals(1, stats?.duplicateId)
        assertEquals(0, stats?.unknownId)
    }

    @Test
    fun `buildMarkedReplyJson throws blank page error when all items are empty sfx and flags excessive unknown ids`() {
        val detected = listOf(
            DetectedBox(1, intArrayOf(10, 10, 200, 200), DirectVisionRegionDetector.KIND_TEXT_FREE, 0.8f),
        )
        val allEmptyEx = assertThrows(DirectVisionException::class.java) {
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = """{"items":[{"id":1,"src":"ドキッ","zh":""}]}""",
                detectedRegions = detected,
                w = 800,
                h = 1200,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = null,
            )
        }
        assertEquals("本页没有识别到可译文字", allEmptyEx.userMessage)

        val tooManyUnknown = json.parseToJsonElement(
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = """{"items":[{"id":1,"src":"はい","zh":"好的"},{"id":9,"src":"a","zh":"甲"},{"id":10,"src":"b","zh":"乙"},{"id":11,"src":"c","zh":"丙"}]}""",
                detectedRegions = detected,
                w = 800,
                h = 1200,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = null,
            ),
        ).jsonObject
        assertEquals(true, tooManyUnknown["partial"]?.jsonPrimitive?.boolean)
        assertEquals(1, tooManyUnknown["groups"]!!.jsonArray.size)
    }

    @Test
    fun `buildMarkedReplyJson accepts top-level names array and glossaryOnly omits namesVersion`() {
        val detected = listOf(
            DetectedBox(1, intArrayOf(50, 60, 260, 240), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.9f),
            DetectedBox(2, intArrayOf(300, 100, 560, 320), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.88f),
        )
        val raw = """
            {
              "items": [
                {"id": 1, "src": "イヴ優シイ！", "zh": "伊芙好温柔！"},
                {"id": 2, "src": "頼むぜワニャ！", "zh": "拜托了鳄喵！"}
              ],
              "names": [
                {"src": "イヴ", "zh": "伊芙", "kind": "人物"},
                {"src": "ワニャ", "zh": "鳄喵", "kind": "人物"},
                {"src": "幻覚名", "zh": "幻觉名", "kind": "人物"}
              ]
            }
        """.trimIndent()

        var stats: DirectVisionValidator.MarkedStats? = null
        val fullReply = json.parseToJsonElement(
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = raw,
                detectedRegions = detected,
                w = 867,
                h = 1920,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = """{"visualFacts":true,"fixed":{},"learned":{}}""",
                onReport = { stats = it },
            ),
        ).jsonObject
        assertEquals(1, fullReply["namesVersion"]?.jsonPrimitive?.int)
        assertEquals(false, fullReply["partial"]?.jsonPrimitive?.boolean)
        val names = fullReply["names"]!!.jsonArray
        assertEquals(2, names.size)
        assertEquals("イヴ", names[0].jsonObject["src"]?.jsonPrimitive?.content)
        assertEquals("伊芙", names[0].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals("ワニャ", names[1].jsonObject["src"]?.jsonPrimitive?.content)
        assertEquals("鳄喵", names[1].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals(2, stats?.namesCollected)

        // glossaryOnly does not emit namesVersion/names
        val glossaryReply = json.parseToJsonElement(
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = raw,
                detectedRegions = detected,
                w = 867,
                h = 1920,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = """{"glossaryOnly":true,"visualFacts":false,"fixed":{"イヴ":"伊芙"}}""",
            ),
        ).jsonObject
        assertNull(glossaryReply["namesVersion"])
        assertNull(glossaryReply["names"])
        assertEquals(2, glossaryReply["groups"]!!.jsonArray.size)
    }

    @Test
    fun `model box buildReplyJson ignores blank sfx zh without marking partial or dropping names`() {
        val raw = """
            {
              "groups": [
                {"src": "ニコッ", "zh": "", "box": [10, 10, 120, 80]},
                {"src": "イヴ様…", "zh": "伊芙大人…", "box": [100, 200, 360, 420], "names": [{"src": "イヴ", "zh": "伊芙", "kind": "人物"}]}
              ]
            }
        """.trimIndent()
        val reply = json.parseToJsonElement(
            DirectVisionValidator.buildReplyJson(
                rawModelText = raw,
                w = 1000,
                h = 1000,
                imageHash = sampleHash,
                model = "qwen3-vl-plus",
                coordMode = DirectCoordMode.NORM_1000,
                memoryJson = """{"visualFacts":true,"fixed":{},"learned":{}}""",
            ),
        ).jsonObject
        assertEquals(false, reply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(1, reply["groups"]!!.jsonArray.size)
        assertEquals(1, reply["names"]!!.jsonArray.size)
        assertEquals("伊芙", reply["names"]!!.jsonArray[0].jsonObject["zh"]?.jsonPrimitive?.content)
    }

    @Test
    fun `buildMarkedReplyJson marks partial and drops names on any damaged known box or invalid row`() {
        val memory = """{"visualFacts":true,"characters":["林岚"],"fixed":{},"learned":{}}"""
        val normalRegions = listOf(
            DetectedBox(1, intArrayOf(40, 40, 300, 200), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.92f),
            DetectedBox(2, intArrayOf(340, 40, 640, 200), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.90f),
            DetectedBox(3, intArrayOf(40, 260, 300, 420), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.88f),
        )
        val validItem1 = """{"id":1,"src":"リンラン、行くよ！","zh":"林岚，出发吧！","names":[{"src":"リンラン","zh":"林岚","kind":"人物"}]}"""
        val validItem3 = """{"id":3,"src":"了解！","zh":"收到！"}"""

        fun parseMarked(raw: String, regions: List<DetectedBox> = normalRegions): Pair<JsonObject, DirectVisionValidator.MarkedStats> {
            var stats: DirectVisionValidator.MarkedStats? = null
            val encoded = DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = raw,
                detectedRegions = regions,
                w = 800,
                h = 1200,
                imageHash = sampleHash,
                model = "fictional-vl-1",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = memory,
                onReport = { stats = it },
            )
            return json.parseToJsonElement(encoded).jsonObject to stats!!
        }

        // 1. Oversized zh on a single known box -> must be partial=true and empty names
        val longZh = "译".repeat(501)
        val (overZhReply, overZhStats) = parseMarked("""{"items":[$validItem1,{"id":2,"src":"长句","zh":"$longZh"},$validItem3]}""")
        assertEquals(true, overZhReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(0, overZhReply["names"]!!.jsonArray.size)
        assertNull(overZhReply["observations"])
        assertEquals(1, overZhStats.malformed)
        assertEquals(0, overZhStats.namesCollected)

        // 2. Oversized src on a known box -> must be partial=true
        val longSrc = "a".repeat(501)
        val (overSrcReply, overSrcStats) = parseMarked("""{"items":[$validItem1,{"id":2,"src":"$longSrc","zh":"短译"}]}""")
        assertEquals(true, overSrcReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(0, overSrcReply["names"]!!.jsonArray.size)
        assertEquals(1, overSrcStats.malformed)

        // 3. Missing zh field (distinct from explicit "zh":"") -> must be partial=true
        val (missingZhReply, missingZhStats) = parseMarked("""{"items":[$validItem1,{"id":2,"src":"缺失译文字段"},$validItem3]}""")
        assertEquals(true, missingZhReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(0, missingZhReply["names"]!!.jsonArray.size)
        assertEquals(1, missingZhStats.malformed)
        assertEquals(0, missingZhStats.filteredEmpty)

        // 4. Non-string / null zh field -> must be partial=true
        val (nullZhReply, nullZhStats) = parseMarked("""{"items":[$validItem1,{"id":2,"src":"空值译文","zh":null}]}""")
        assertEquals(true, nullZhReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(0, nullZhReply["names"]!!.jsonArray.size)
        assertEquals(1, nullZhStats.malformed)
        assertEquals(0, nullZhStats.filteredEmpty)

        // 5. Invalid non-object row -> must be partial=true
        val (badRowReply, badRowStats) = parseMarked("""{"items":[$validItem1,"corrupted-row",$validItem3]}""")
        assertEquals(true, badRowReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(0, badRowReply["names"]!!.jsonArray.size)
        assertEquals(1, badRowStats.malformed)

        // 6. Missing required id field on a row -> must be partial=true (not tolerated as extra unknownId)
        val (missingIdReply, missingIdStats) = parseMarked("""{"items":[$validItem1,{"src":"漏编号","zh":"没有编号"},$validItem3]}""")
        assertEquals(true, missingIdReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(0, missingIdReply["names"]!!.jsonArray.size)
        assertEquals(1, missingIdStats.malformed)
        assertEquals(0, missingIdStats.unknownId)

        // 7. Invalid box on a known region (too small / inverted / wrong length) -> must be partial=true
        val badBoxRegions = listOf(
            DetectedBox(1, intArrayOf(40, 40, 300, 200), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.92f),
            DetectedBox(2, intArrayOf(200, 200, 150, 260), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.90f),
            DetectedBox(3, intArrayOf(40, 260, 300, 420), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.88f),
        )
        val (badBoxReply, badBoxStats) = parseMarked(
            """{"items":[$validItem1,{"id":2,"src":"坏框","zh":"倒置坐标"},$validItem3]}""",
            regions = badBoxRegions,
        )
        assertEquals(true, badBoxReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(0, badBoxReply["names"]!!.jsonArray.size)
        assertEquals(1, badBoxStats.malformed)

        val shortBoxRegions = listOf(
            DetectedBox(1, intArrayOf(40, 40, 300, 200), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.92f),
            DetectedBox(2, intArrayOf(10, 10, 100), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.90f),
        )
        val (shortBoxReply, shortBoxStats) = parseMarked(
            """{"items":[$validItem1,{"id":2,"src":"缺边","zh":"三元素坐标"}]}""",
            regions = shortBoxRegions,
        )
        assertEquals(true, shortBoxReply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(1, shortBoxStats.malformed)
    }

    @Test
    fun `buildMarkedReplyJson preserves explicit empty sfx dedup and tolerated extra unknown ids without false partial`() {
        val detected = listOf(
            DetectedBox(1, intArrayOf(40, 40, 260, 180), DirectVisionRegionDetector.KIND_TEXT_FREE, 0.78f),
            DetectedBox(2, intArrayOf(300, 40, 620, 220), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.93f),
            DetectedBox(3, intArrayOf(40, 260, 260, 420), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.85f),
            DetectedBox(4, intArrayOf(300, 260, 620, 420), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.87f),
        )
        // Explicit empty SFX on id=1, valid id=2 with duplicate id=2, omitted id=3, 1 extra unknown id=9
        val raw = """
            {
              "items": [
                {"id": 1, "src": "ドンッ", "zh": ""},
                {"id": 2, "src": "カイト、待って！", "zh": "凯特，等等！", "names": [{"src": "カイト", "zh": "凯特", "kind": "人物"}]},
                {"id": 2, "src": "重复项", "zh": "忽略重复"},
                {"id": 4, "src": "急ごう！", "zh": "快走！"},
                {"id": 9, "src": "多余编号", "zh": "容忍少量未知编号"}
              ]
            }
        """.trimIndent()

        var stats: DirectVisionValidator.MarkedStats? = null
        val reply = json.parseToJsonElement(
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = raw,
                detectedRegions = detected,
                w = 800,
                h = 1200,
                imageHash = sampleHash,
                model = "fictional-vl-1",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = """{"visualFacts":true,"fixed":{},"learned":{}}""",
                onReport = { stats = it },
            ),
        ).jsonObject

        assertEquals(false, reply["partial"]?.jsonPrimitive?.boolean)
        assertEquals(2, reply["groups"]!!.jsonArray.size)
        assertEquals(1, reply["names"]!!.jsonArray.size)
        assertEquals(1, stats?.filteredEmpty)
        assertEquals(1, stats?.duplicateId)
        assertEquals(1, stats?.unknownId)
        assertEquals(0, stats?.malformed)
        assertEquals(1, stats?.namesCollected)
    }

    @Test
    fun `buildMarkedReplyJson does not misclassify all-damaged rows as blank page`() {
        val detected = listOf(
            DetectedBox(1, intArrayOf(40, 40, 260, 180), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.90f),
        )
        val ex = assertThrows(DirectVisionException::class.java) {
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = """{"items":[{"id":1,"src":"没有译文字段"}]}""",
                detectedRegions = detected,
                w = 800,
                h = 1200,
                imageHash = sampleHash,
                model = "fictional-vl-1",
                regionSource = RtDetrComicDetector.SOURCE_ID,
                memoryJson = null,
            )
        }
        assertFalse(ex.userMessage.contains("本页没有识别到可译文字"))
    }
}
