package eu.kanade.tachiyomi.data.translation

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class DirectVisionBatchMemoryTest {
    private val json = Json { ignoreUnknownKeys = true }
    private var server: HttpServer? = null

    @AfterEach
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    private fun startServer(handler: (HttpExchange) -> Unit): String {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { exchange ->
            try {
                handler(exchange)
            } finally {
                exchange.close()
            }
        }
        srv.start()
        server = srv
        return "http://127.0.0.1:${srv.address.port}"
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @Test
    fun `validateBatchResult extracts verified terms conflicts facts and summary while dropping hallucinations`() {
        val pages = listOf(
            MemoryPage(
                chapter = 10L,
                index = 0,
                hash = "h1",
                lines = listOf(
                    MemoryLine("イヴ優シイ！", "伊芙好温柔！"),
                    MemoryLine("", "空原文应被跳过"),
                    MemoryLine("頼むぜワニャ！", "拜托你了鳄喵！"),
                ),
            ),
            MemoryPage(
                chapter = 10L,
                index = 1,
                hash = "h2",
                lines = listOf(
                    MemoryLine("지훈은 민수의 형이자 남자다.", "智勋是民秀的哥哥，也是男孩子。"),
                    MemoryLine("ワニャ行くぞ", "汪喵走吧"),
                ),
            ),
        )

        val lines = DirectVisionBatchMemory.buildLines(pages)
        assertEquals(listOf("P1G1", "P1G3", "P2G1", "P2G2"), lines.map { it.id })

        val rawModelText = """
            <think>分析本批台词，提取专名、冲突、人物关系和剧情摘要。</think>
            ```json
            {
              "terms": [
                {"src": "イヴ", "zh": "伊芙", "kind": "人物", "ids": ["P1G1"]},
                {"src": "ワニャ", "zh": "鳄喵", "kind": "人物", "ids": ["P1G3"]},
                {"src": "幻覚名", "zh": "幻觉名", "kind": "人物", "ids": ["P1G1"]},
                {"src": "先生", "zh": "老师", "kind": "人物", "ids": ["P1G1"]}
              ],
              "conflicts": [
                {"src": "ワニャ", "variants": ["鳄喵", "汪喵"], "ids": ["P1G3", "P2G2"]}
              ],
              "facts": [
                {"subject": "지훈", "field": "关系", "target": "민수", "value": "哥哥", "level": "明示", "ids": ["P2G1"], "reason": "原文明确指出智勋是民秀哥哥"},
                {"subject": "지훈", "field": "性别", "target": "", "value": "男", "level": "明示", "ids": ["P2G1"], "reason": "原文写明男孩子"},
                {"subject": "イヴ", "field": "性别", "target": "", "value": "女", "level": "明示", "ids": ["P1G1"], "reason": "猜测"}
              ],
              "summary": {"text": "伊芙与鳄喵同行，智勋表明自己是民秀的哥哥。", "ids": ["P1G1", "P2G1"]}
            }
            ```
        """.trimIndent()

        val resultStr = DirectVisionBatchMemory.validateBatchResult(rawModelText, lines, usageTokens = 512L)
        val result = json.parseToJsonElement(resultStr).jsonObject

        assertEquals(512L, result["usage"]?.jsonPrimitive?.long)
        assertEquals("伊芙与鳄喵同行，智勋表明自己是民秀的哥哥。", result["summary"]?.jsonPrimitive?.content)

        val entries = result["entries"]!!.jsonArray.map { it.jsonObject }
        // Verified terms: イヴ->伊芙 (P1G1), ワニャ->鳄喵 (P1G3), plus conflict ワニャ->汪喵 (P2G2)
        val termPairs = entries.filter { it["field"]?.jsonPrimitive?.content == "译名" }
            .map { Triple(it["subject"]!!.jsonPrimitive.content, it["value"]!!.jsonPrimitive.content, it["page"]!!.jsonPrimitive.int) }
        assertTrue(Triple("イヴ", "伊芙", 0) in termPairs)
        assertTrue(Triple("ワニャ", "鳄喵", 0) in termPairs)
        assertTrue(Triple("ワニャ", "汪喵", 1) in termPairs)
        assertFalse(termPairs.any { it.first == "幻覚名" || it.first == "先生" })

        // Verified facts: 지훈->关系(哥哥), 지훈->性别(男); ungrounded イヴ->性别(女) must be dropped
        val factEntries = entries.filter { it["field"]?.jsonPrimitive?.content != "译名" }
        assertEquals(2, factEntries.size)
        val relation = factEntries.first { it["field"]?.jsonPrimitive?.content == "关系" }
        assertEquals("지훈", relation["subject"]?.jsonPrimitive?.content)
        assertEquals("민수", relation["target"]?.jsonPrimitive?.content)
        assertEquals("哥哥", relation["value"]?.jsonPrimitive?.content)
        assertEquals(false, relation["inferred"]?.jsonPrimitive?.boolean)
        assertEquals(1, relation["page"]?.jsonPrimitive?.int)
        assertEquals(0, relation["line"]?.jsonPrimitive?.int)
    }

    @Test
    fun `analyzeMemoryBatch sends text-only completion retries 400 without thinking and parses usage`() = runBlocking {
        val capturedBodies = CopyOnWriteArrayList<String>()
        val base = startServer { ex ->
            val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            capturedBodies.add(body)
            val parsed = json.parseToJsonElement(body).jsonObject
            if (parsed.containsKey("enable_thinking")) {
                respond(ex, 400, """{"error":{"message":"Unsupported enable_thinking"}}""")
            } else {
                respond(
                    ex,
                    200,
                    """
                    {
                      "choices": [
                        {
                          "finish_reason": "stop",
                          "message": {
                            "role": "assistant",
                            "content": "{\"terms\":[{\"src\":\"イヴ\",\"zh\":\"伊芙\",\"kind\":\"人物\",\"ids\":[\"P1G1\"]}],\"facts\":[],\"conflicts\":[],\"summary\":{\"text\":\"伊芙出场。\",\"ids\":[\"P1G1\"]}}"
                          }
                        }
                      ],
                      "usage": {"total_tokens": 321}
                    }
                    """.trimIndent(),
                )
            }
        }

        val cfg = DirectVisionConfig(
            baseUrl = "$base/v1",
            apiKey = "sk-batch",
            model = "qwen3-vl-plus",
            disableThinking = true,
        )
        val batch = MemoryBatch(
            pages = listOf(
                MemoryPage(1L, 0, "hash-1", listOf(MemoryLine("イヴ様…", "伊芙大人…"))),
            ),
        )

        val resultStr = DirectVisionClient().analyzeMemoryBatch(cfg, batch)
        assertEquals(2, capturedBodies.size)
        assertTrue(json.parseToJsonElement(capturedBodies[0]).jsonObject.containsKey("enable_thinking"))
        assertFalse(json.parseToJsonElement(capturedBodies[1]).jsonObject.containsKey("enable_thinking"))
        // Must be text-only (no image_url)
        assertFalse(capturedBodies[1].contains("image_url"))

        val result = json.parseToJsonElement(resultStr).jsonObject
        assertEquals(321L, result["usage"]?.jsonPrimitive?.long)
        assertEquals("伊芙出场。", result["summary"]?.jsonPrimitive?.content)
        assertEquals(1, result["entries"]!!.jsonArray.size)
        assertEquals("イヴ", result["entries"]!!.jsonArray[0].jsonObject["subject"]?.jsonPrimitive?.content)

        // Empty batch returns valid empty JSON without making HTTP requests
        val emptyResult = json.parseToJsonElement(
            DirectVisionClient().analyzeMemoryBatch(cfg, MemoryBatch(pages = emptyList())),
        ).jsonObject
        assertEquals(0, emptyResult["entries"]!!.jsonArray.size)
        assertNull(emptyResult["summary"])
    }
}
