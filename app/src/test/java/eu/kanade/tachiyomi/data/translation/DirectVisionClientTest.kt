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
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DirectVisionClientTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val sampleHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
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

    private fun respond(exchange: HttpExchange, status: Int, body: String, headers: Map<String, String> = emptyMap()) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @Test
    fun `url resolution and https enforcement work for public and private hosts`() {
        val client = DirectVisionClient()

        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            client.resolveCompletionsUrl("https://dashscope.aliyuncs.com/compatible-mode/v1").toString(),
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/models",
            client.resolveModelsUrl("https://dashscope.aliyuncs.com/compatible-mode/v1").toString(),
        )

        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/chat/completions",
            client.resolveCompletionsUrl("https://open.bigmodel.cn/api/paas/v4/").toString(),
        )
        assertEquals(
            "https://open.bigmodel.cn/api/paas/v4/models",
            client.resolveModelsUrl("https://open.bigmodel.cn/api/paas/v4/").toString(),
        )

        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            client.resolveCompletionsUrl("https://api.openai.com").toString(),
        )
        assertEquals(
            "https://api.openai.com/v1/models",
            client.resolveModelsUrl("https://api.openai.com").toString(),
        )

        assertEquals(
            "https://relay.example.com/custom/chat/completions",
            client.resolveCompletionsUrl("https://relay.example.com/custom/chat/completions").toString(),
        )
        assertEquals(
            "https://relay.example.com/custom/models",
            client.resolveModelsUrl("https://relay.example.com/custom/chat/completions").toString(),
        )

        // Private / LAN / Tailscale / Loopback HTTP allowed
        assertEquals(
            "http://127.0.0.1:8080/v1/chat/completions",
            client.resolveCompletionsUrl("http://127.0.0.1:8080/v1").toString(),
        )
        assertEquals(
            "http://localhost:11434/v1/chat/completions",
            client.resolveCompletionsUrl("http://localhost:11434/v1").toString(),
        )
        assertEquals(
            "http://192.168.1.20:8000/v1/chat/completions",
            client.resolveCompletionsUrl("http://192.168.1.20:8000/v1").toString(),
        )
        assertEquals(
            "http://10.0.0.8/v1/chat/completions",
            client.resolveCompletionsUrl("http://10.0.0.8/v1").toString(),
        )
        assertEquals(
            "http://172.16.5.2/v1/chat/completions",
            client.resolveCompletionsUrl("http://172.16.5.2/v1").toString(),
        )
        assertEquals(
            "http://100.64.12.34:8080/v1/chat/completions",
            client.resolveCompletionsUrl("http://100.64.12.34:8080/v1").toString(),
        )
        assertEquals(
            "http://100.127.255.1/v1/chat/completions",
            client.resolveCompletionsUrl("http://100.127.255.1/v1").toString(),
        )

        // Public HTTP rejected
        assertThrows(DirectVisionException::class.java) {
            client.resolveCompletionsUrl("http://api.openai.com/v1")
        }
        assertThrows(DirectVisionException::class.java) {
            client.resolveCompletionsUrl("http://8.8.8.8/v1")
        }
        assertThrows(DirectVisionException::class.java) {
            client.resolveCompletionsUrl("http://100.63.0.1/v1")
        }
        assertThrows(DirectVisionException::class.java) {
            client.resolveCompletionsUrl("http://100.128.0.1/v1")
        }
        assertThrows(DirectVisionException::class.java) {
            client.resolveCompletionsUrl("https://api.openai.com/v1?foo=bar")
        }
    }

    @Test
    fun `translatePage sends bearer auth and image payload and returns valid reply json`() = runBlocking {
        var capturedAuth: String? = null
        var capturedPath: String? = null
        var capturedBody: String? = null

        val base = startServer { ex ->
            capturedAuth = ex.requestHeaders.getFirst("Authorization")
            capturedPath = ex.requestURI.path
            capturedBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            val responseJson = """
                {
                  "id": "chatcmpl-1",
                  "model": "qwen3-vl-plus",
                  "choices": [
                    {
                      "index": 0,
                      "finish_reason": "stop",
                      "message": {
                        "role": "assistant",
                        "content": [
                          {"type": "text", "text": "[{\"src\":\"おはよう\",\"zh\":\"早上好\",\"box\":[100,200,500,400]}]"}
                        ]
                      }
                    }
                  ]
                }
            """.trimIndent()
            respond(ex, 200, responseJson)
        }

        val cfg = DirectVisionConfig(
            baseUrl = "$base/v1",
            apiKey = "secret-key-123",
            model = "qwen3-vl-plus",
            coordMode = DirectCoordMode.NORM_1000,
            disableThinking = true,
        )
        val replyStr = DirectVisionClient().translatePage(
            config = cfg,
            jpegBase64 = "TESTJPEGBASE64",
            w = 1000,
            h = 1000,
            imageHash = sampleHash,
            memoryJson = null,
        )

        assertEquals("Bearer secret-key-123", capturedAuth)
        assertEquals("/v1/chat/completions", capturedPath)
        val reqObj = json.parseToJsonElement(capturedBody!!).jsonObject
        assertEquals(false, reqObj["enable_thinking"]?.jsonPrimitive?.boolean)
        assertEquals(false, reqObj["stream"]?.jsonPrimitive?.boolean)

        val reply = json.parseToJsonElement(replyStr).jsonObject
        assertEquals(sampleHash, reply["hash"]?.jsonPrimitive?.content)
        assertEquals("qwen3-vl-plus", reply["model"]?.jsonPrimitive?.content)
        assertEquals(7, reply["pv"]?.jsonPrimitive?.int)
        assertEquals(false, reply["partial"]?.jsonPrimitive?.boolean)
        val g0 = reply["groups"]!!.jsonArray[0].jsonObject
        assertEquals("おはよう", g0["src"]?.jsonPrimitive?.content)
        assertEquals("早上好", g0["zh"]?.jsonPrimitive?.content)
        assertEquals(listOf(100, 200, 500, 400), g0["box"]!!.jsonArray.map { it.jsonPrimitive.int })
    }

    @Test
    fun `http 400 automatically retries once without thinking parameter`() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>()
        val base = startServer { ex ->
            val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            bodies.add(body)
            val parsed = json.parseToJsonElement(body).jsonObject
            if (parsed.containsKey("enable_thinking")) {
                respond(ex, 400, """{"error":{"message":"Unknown parameter: enable_thinking"}}""")
            } else {
                respond(
                    ex,
                    200,
                    """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"[{\"src\":\"行くぞ\",\"zh\":\"走吧\",\"box\":[100,100,400,300]}]"}}]}""",
                )
            }
        }

        val cfg = DirectVisionConfig(
            baseUrl = "$base/v1",
            apiKey = "sk-test",
            model = "custom-vl",
            disableThinking = true,
        )
        val replyStr = DirectVisionClient().translatePage(cfg, "IMG", 1000, 1000, sampleHash, null)
        assertEquals(2, bodies.size)
        assertTrue(json.parseToJsonElement(bodies[0]).jsonObject.containsKey("enable_thinking"))
        assertFalse(json.parseToJsonElement(bodies[1]).jsonObject.containsKey("enable_thinking"))
        assertEquals(1, json.parseToJsonElement(replyStr).jsonObject["groups"]!!.jsonArray.size)
    }

    @Test
    fun `http 401 403 429 503 and timeout map to expected exceptions`() {
        val statusCode = AtomicInteger(401)
        val delayMs = AtomicInteger(0)
        val base = startServer { ex ->
            ex.requestBody.use { it.readBytes() }
            val wait = delayMs.get()
            if (wait > 0) Thread.sleep(wait.toLong())
            when (val code = statusCode.get()) {
                429 -> respond(
                    ex,
                    429,
                    """{"error":{"message":"Rate limit reached"}}""",
                    headers = mapOf("Retry-After" to "7"),
                )
                else -> respond(ex, code, """{"error":{"message":"err-$code"}}""")
            }
        }

        val cfg = DirectVisionConfig(
            baseUrl = "$base/v1",
            apiKey = "sk-test",
            model = "qwen3-vl-plus",
            disableThinking = false,
        )
        val client = DirectVisionClient()

        // 401
        statusCode.set(401)
        val ex401 = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.translatePage(cfg, "IMG", 1000, 1000, sampleHash, null) }
        }
        assertEquals(401, ex401.httpStatus)
        assertFalse(ex401.retryable)

        // 403
        statusCode.set(403)
        val ex403 = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.translatePage(cfg, "IMG", 1000, 1000, sampleHash, null) }
        }
        assertEquals(403, ex403.httpStatus)
        assertFalse(ex403.retryable)

        // 429 with Retry-After
        statusCode.set(429)
        val ex429 = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.translatePage(cfg, "IMG", 1000, 1000, sampleHash, null) }
        }
        assertEquals(429, ex429.httpStatus)
        assertTrue(ex429.rateLimited)
        assertEquals(7000L, ex429.retryAfterMs)

        // 503 must NOT auto-retry (upstream relay may have already processed/billed)
        statusCode.set(503)
        val ex503 = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.translatePage(cfg, "IMG", 1000, 1000, sampleHash, null) }
        }
        assertEquals(503, ex503.httpStatus)
        assertFalse(ex503.retryable)

        // 504 gateway timeout must NOT auto-retry (upstream may already have billed)
        statusCode.set(504)
        val ex504 = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.translatePage(cfg, "IMG", 1000, 1000, sampleHash, null) }
        }
        assertEquals(504, ex504.httpStatus)
        assertFalse(ex504.retryable)

        // Read timeout must NOT auto-retry (server may already be processing/charging)
        statusCode.set(200)
        delayMs.set(800)
        val shortTimeoutClient = DirectVisionClient(
            OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(150, TimeUnit.MILLISECONDS)
                .callTimeout(300, TimeUnit.MILLISECONDS)
                .build(),
        )
        val exTimeout = assertThrows(DirectVisionException::class.java) {
            runBlocking { shortTimeoutClient.translatePage(cfg, "IMG", 1000, 1000, sampleHash, null) }
        }
        assertFalse(exTimeout.retryable)
        assertTrue(exTimeout.userMessage.contains("超时"))
    }

    @Test
    fun `api key reuse is strictly bound to matching origin and never leaks to a new host`() {
        assertEquals(
            "sk-dashscope",
            DirectVisionConfig.resolveEffectiveApiKey(
                enteredKey = "",
                savedKey = "sk-dashscope",
                savedBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                currentBaseUrl = "https://dashscope.aliyuncs.com/v1",
            ),
        )
        // Switching provider/relay host must NOT carry over the saved key
        assertEquals(
            "",
            DirectVisionConfig.resolveEffectiveApiKey(
                enteredKey = "",
                savedKey = "sk-dashscope",
                savedBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                currentBaseUrl = "https://relay.other-provider.com/v1",
            ),
        )
        // Changing port or scheme also counts as a different origin
        assertEquals(
            "",
            DirectVisionConfig.resolveEffectiveApiKey(
                enteredKey = "",
                savedKey = "sk-local",
                savedBaseUrl = "http://127.0.0.1:8000/v1",
                currentBaseUrl = "http://127.0.0.1:9000/v1",
            ),
        )
        // Explicitly typed new key is always accepted
        assertEquals(
            "sk-new-relay",
            DirectVisionConfig.resolveEffectiveApiKey(
                enteredKey = "sk-new-relay",
                savedKey = "sk-dashscope",
                savedBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                currentBaseUrl = "https://relay.other-provider.com/v1",
            ),
        )
    }

    @Test
    fun `AutoGptSlotPolicy reserves express priority slot for current reading page over prefetches`() {
        // When background prefetches fill all limit slots (running == 2, limit == 2, anchorRunning == 0):
        assertFalse(AutoGptSlotPolicy.canStart(isAnchor = false, running = 2, anchorRunning = 0, limit = 2))
        assertTrue(AutoGptSlotPolicy.canStart(isAnchor = true, running = 2, anchorRunning = 0, limit = 2))
        // Once anchor express slot is already in use, a second anchor waits
        assertFalse(AutoGptSlotPolicy.canStart(isAnchor = true, running = 3, anchorRunning = 1, limit = 2))
        assertFalse(AutoGptSlotPolicy.canStart(isAnchor = false, running = 3, anchorRunning = 1, limit = 2))
        // Normal capacity still works when running < limit
        assertTrue(AutoGptSlotPolicy.canStart(isAnchor = false, running = 1, anchorRunning = 0, limit = 2))
    }

    @Test
    fun `testConnection sends minimal max_tokens request and supports 400 fallback`() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        val base = startServer { ex ->
            val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            requests.add(body)
            val parsed = json.parseToJsonElement(body).jsonObject
            if (parsed.containsKey("enable_thinking")) {
                respond(ex, 400, """{"error":{"message":"unsupported enable_thinking"}}""")
            } else {
                respond(
                    ex,
                    200,
                    """{"model":"qwen3-vl-plus-2025","choices":[{"message":{"role":"assistant","content":"OK"}}]}""",
                )
            }
        }

        val cfg = DirectVisionConfig(
            baseUrl = "$base/v1",
            apiKey = "sk-test",
            model = "qwen3-vl-plus",
            disableThinking = true,
        )
        val res = DirectVisionClient().testConnection(cfg)
        assertEquals("qwen3-vl-plus-2025", res.model)
        assertTrue(res.elapsedMs >= 1L)
        assertEquals(2, requests.size)
        val second = json.parseToJsonElement(requests[1]).jsonObject
        assertEquals(16, second["max_tokens"]?.jsonPrimitive?.int)
        assertNull(second["enable_thinking"])
    }

    @Test
    fun `probeReachable treats 200 404 405 as online and fails on 401 403 or unreachable`() = runBlocking {
        val status = AtomicInteger(200)
        val capturedMethods = CopyOnWriteArrayList<String>()
        val capturedPaths = CopyOnWriteArrayList<String>()
        val base = startServer { ex ->
            capturedMethods.add(ex.requestMethod)
            capturedPaths.add(ex.requestURI.path)
            respond(ex, status.get(), """{"data":[]}""")
        }

        val cfg = DirectVisionConfig(
            baseUrl = "$base/v1",
            apiKey = "sk-probe",
            model = "qwen3-vl-plus",
        )
        val client = DirectVisionClient()

        // 200 -> online
        status.set(200)
        assertTrue(client.probeReachable(cfg))

        // 404 -> online
        status.set(404)
        assertTrue(client.probeReachable(cfg))

        // 405 -> online
        status.set(405)
        assertTrue(client.probeReachable(cfg))

        assertEquals(listOf("GET", "GET", "GET"), capturedMethods)
        assertEquals(listOf("/v1/models", "/v1/models", "/v1/models"), capturedPaths)

        // 401 -> non-retryable auth failure
        status.set(401)
        val ex401 = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.probeReachable(cfg) }
        }
        assertEquals(401, ex401.httpStatus)
        assertFalse(ex401.retryable)

        // 403 -> non-retryable auth failure
        status.set(403)
        val ex403 = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.probeReachable(cfg) }
        }
        assertEquals(403, ex403.httpStatus)
        assertFalse(ex403.retryable)

        // Network unreachable (closed port) -> retryable exception
        val unusedPort = ServerSocket(0).use { it.localPort }
        val unreachableCfg = cfg.copy(baseUrl = "http://127.0.0.1:$unusedPort/v1")
        val exNet = assertThrows(DirectVisionException::class.java) {
            runBlocking { client.probeReachable(unreachableCfg) }
        }
        assertTrue(exNet.retryable)
    }

    @Test
    fun `translateMarkedPage sends markup prompt retries 400 without thinking and maps boxes by id`() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>()
        val base = startServer { ex ->
            val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
            bodies.add(body)
            val parsed = json.parseToJsonElement(body).jsonObject
            if (parsed.containsKey("enable_thinking")) {
                respond(ex, 400, """{"error":{"message":"Unknown parameter: enable_thinking"}}""")
            } else {
                respond(
                    ex,
                    200,
                    """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"items\":[{\"id\":1,\"src\":\"ニコッ\",\"zh\":\"\"},{\"id\":2,\"src\":\"おはよう\",\"zh\":\"早上好\"}]}"}}]}""",
                )
            }
        }

        val cfg = DirectVisionConfig(
            baseUrl = "$base/v1",
            apiKey = "sk-som",
            model = "qwen3-vl-plus",
            detectMode = DirectDetectMode.SET_OF_MARK,
            disableThinking = true,
        )
        val regions = listOf(
            DetectedBox(1, intArrayOf(30, 40, 120, 90), DirectVisionRegionDetector.KIND_TEXT_FREE, 0.7f),
            DetectedBox(2, intArrayOf(300, 100, 620, 380), DirectVisionRegionDetector.KIND_TEXT_BUBBLE, 0.92f),
        )

        val replyStr = DirectVisionClient().translateMarkedPage(
            config = cfg,
            markedJpegBase64 = "MARKEDB64",
            detectedRegions = regions,
            w = 867,
            h = 1920,
            imageHash = sampleHash,
            regionSource = RtDetrComicDetector.SOURCE_ID,
            memoryJson = null,
        )

        assertEquals(2, bodies.size)
        assertTrue(json.parseToJsonElement(bodies[0]).jsonObject.containsKey("enable_thinking"))
        assertFalse(json.parseToJsonElement(bodies[1]).jsonObject.containsKey("enable_thinking"))

        val reply = json.parseToJsonElement(replyStr).jsonObject
        assertEquals(1, reply["markVersion"]?.jsonPrimitive?.int)
        assertEquals(RtDetrComicDetector.SOURCE_ID, reply["regionSource"]?.jsonPrimitive?.content)
        assertEquals(false, reply["partial"]?.jsonPrimitive?.boolean)
        val groups = reply["groups"]!!.jsonArray
        assertEquals(1, groups.size)
        assertEquals("早上好", groups[0].jsonObject["zh"]?.jsonPrimitive?.content)
        assertEquals(listOf(300, 100, 620, 380), groups[0].jsonObject["box"]!!.jsonArray.map { it.jsonPrimitive.int })
    }
}
