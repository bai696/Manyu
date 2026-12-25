package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class DirectVisionClient(
    private val httpClient: OkHttpClient = sharedClient,
) {
    data class TestResult(
        val model: String,
        val elapsedMs: Long,
    )

    private data class HttpReply(
        val code: Int,
        val body: String,
        val retryAfterHeader: String?,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun resolveCompletionsUrl(baseUrl: String): HttpUrl {
        val url = parseAndValidateBaseUrl(baseUrl)
        val path = url.encodedPath.trimEnd('/')
        return when {
            path.endsWith("/chat/completions") -> url.newBuilder().encodedPath(path).build()
            path.isEmpty() -> url.newBuilder().encodedPath("/v1/chat/completions").build()
            else -> url.newBuilder().encodedPath("$path/chat/completions").build()
        }
    }

    fun resolveModelsUrl(baseUrl: String): HttpUrl {
        val url = parseAndValidateBaseUrl(baseUrl)
        val path = url.encodedPath.trimEnd('/')
        return when {
            path.endsWith("/chat/completions") -> {
                val base = path.removeSuffix("/chat/completions")
                val target = if (base.isEmpty()) "/v1/models" else "$base/models"
                url.newBuilder().encodedPath(target).build()
            }
            path.endsWith("/models") -> url.newBuilder().encodedPath(path).build()
            path.isEmpty() -> url.newBuilder().encodedPath("/v1/models").build()
            else -> url.newBuilder().encodedPath("$path/models").build()
        }
    }

    suspend fun translatePage(
        config: DirectVisionConfig,
        jpegBase64: String,
        w: Int,
        h: Int,
        imageHash: String,
        memoryJson: String?,
        onPhase: (String) -> Unit = {},
        englishManhwaHint: Boolean = false,
    ): String {
        val clean = config.normalized()
        validateConfig(clean)
        val endpoint = resolveCompletionsUrl(clean.baseUrl)
        onPhase("云端请求")

        val sentThinking = DirectVisionPrompt.willIncludeThinkingParam(clean, includeThinkingToggle = true)
        var bodyJson = DirectVisionPrompt.buildRequestJson(
            config = clean,
            jpegBase64 = jpegBase64,
            w = w,
            h = h,
            memoryJson = memoryJson,
            includeThinkingToggle = true,
            englishManhwaHint = englishManhwaHint,
        )
        var reply = postJson(endpoint, clean.apiKey, bodyJson, httpClient)

        if (reply.code == 400 && sentThinking) {
            bodyJson = DirectVisionPrompt.buildRequestJson(
                config = clean,
                jpegBase64 = jpegBase64,
                w = w,
                h = h,
                memoryJson = memoryJson,
                includeThinkingToggle = false,
                englishManhwaHint = englishManhwaHint,
            )
            reply = postJson(endpoint, clean.apiKey, bodyJson, httpClient)
        }

        ensureSuccess(reply)

        onPhase("结果校验")
        val extracted = extractAssistantText(reply.body)
        return try {
            DirectVisionValidator.buildReplyJson(
                rawModelText = extracted.text,
                w = w,
                h = h,
                imageHash = imageHash,
                model = clean.model,
                coordMode = clean.coordMode,
                memoryJson = memoryJson,
            )
        } catch (e: DirectVisionException) {
            if (extracted.truncated && e.userMessage == "译文不是完整 JSON") {
                throw DirectVisionException("结果校验", "模型输出被截断（超出最大长度）", cause = e)
            }
            throw e
        }
    }

    suspend fun translateMarkedPage(
        config: DirectVisionConfig,
        markedJpegBase64: String,
        detectedRegions: List<DetectedBox>,
        w: Int,
        h: Int,
        imageHash: String,
        regionSource: String,
        memoryJson: String?,
        onPhase: (String) -> Unit = {},
        englishManhwaHint: Boolean = false,
    ): String {
        val clean = config.normalized()
        validateConfig(clean)
        val endpoint = resolveCompletionsUrl(clean.baseUrl)
        onPhase("云端请求")

        val sentThinking = DirectVisionPrompt.willIncludeThinkingParam(clean, includeThinkingToggle = true)
        var bodyJson = DirectVisionMarkupPrompt.buildRequestJson(
            config = clean,
            markedJpegBase64 = markedJpegBase64,
            regionCount = detectedRegions.size,
            memoryJson = memoryJson,
            includeThinkingToggle = true,
            englishManhwaHint = englishManhwaHint,
        )
        var reply = postJson(endpoint, clean.apiKey, bodyJson, httpClient)

        if (reply.code == 400 && sentThinking) {
            bodyJson = DirectVisionMarkupPrompt.buildRequestJson(
                config = clean,
                markedJpegBase64 = markedJpegBase64,
                regionCount = detectedRegions.size,
                memoryJson = memoryJson,
                includeThinkingToggle = false,
                englishManhwaHint = englishManhwaHint,
            )
            reply = postJson(endpoint, clean.apiKey, bodyJson, httpClient)
        }

        ensureSuccess(reply)

        onPhase("结果校验")
        val extracted = extractAssistantText(reply.body)
        return try {
            DirectVisionValidator.buildMarkedReplyJson(
                rawModelText = extracted.text,
                detectedRegions = detectedRegions,
                w = w,
                h = h,
                imageHash = imageHash,
                model = clean.model,
                regionSource = regionSource,
                memoryJson = memoryJson,
            )
        } catch (e: DirectVisionException) {
            if (extracted.truncated && e.userMessage == "译文不是完整 JSON") {
                throw DirectVisionException("结果校验", "模型输出被截断（超出最大长度）", cause = e)
            }
            throw e
        }
    }

    suspend fun analyzeMemoryBatch(
        config: DirectVisionConfig,
        batch: MemoryBatch,
    ): String {
        val clean = config.normalized()
        validateConfig(clean)
        val lines = DirectVisionBatchMemory.buildLines(batch.pages)
        if (lines.isEmpty()) return """{"entries":[],"usage":0}"""

        val endpoint = resolveCompletionsUrl(clean.baseUrl)
        val sentThinking = DirectVisionPrompt.willIncludeThinkingParam(clean, includeThinkingToggle = true)
        var bodyJson = DirectVisionBatchMemory.buildRequestJson(clean, lines, includeThinkingToggle = true)
        var reply = postJson(endpoint, clean.apiKey, bodyJson, httpClient)

        if (reply.code == 400 && sentThinking) {
            bodyJson = DirectVisionBatchMemory.buildRequestJson(clean, lines, includeThinkingToggle = false)
            reply = postJson(endpoint, clean.apiKey, bodyJson, httpClient)
        }

        ensureSuccess(reply)
        val extracted = extractAssistantText(reply.body)
        val totalTokens = extractTotalTokens(reply.body)
        return try {
            DirectVisionBatchMemory.validateBatchResult(
                rawModelText = extracted.text,
                lines = lines,
                usageTokens = totalTokens,
            )
        } catch (e: DirectVisionException) {
            if (extracted.truncated && e.userMessage == "译文不是完整 JSON") {
                throw DirectVisionException("后台整理", "集中记忆输出被截断", cause = e)
            }
            throw e
        }
    }

    suspend fun testConnection(config: DirectVisionConfig): TestResult {
        val clean = config.normalized()
        validateConfig(clean)
        val endpoint = resolveCompletionsUrl(clean.baseUrl)
        val testClient = httpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .build()

        val startMs = System.nanoTime()
        val sentThinking = DirectVisionPrompt.willIncludeThinkingParam(clean, includeThinkingToggle = true)
        var bodyJson = DirectVisionPrompt.buildPingRequestJson(clean, includeThinkingToggle = true)
        var reply = postJson(endpoint, clean.apiKey, bodyJson, testClient)

        if (reply.code == 400 && sentThinking) {
            bodyJson = DirectVisionPrompt.buildPingRequestJson(clean, includeThinkingToggle = false)
            reply = postJson(endpoint, clean.apiKey, bodyJson, testClient)
        }

        ensureSuccess(reply)
        val parsed = parseChatResponseObject(reply.body)
        val returnedModel = (parsed["model"] as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { clean.model }
        val choices = parsed["choices"] as? JsonArray
        if (choices == null || choices.isEmpty()) {
            throw DirectVisionException("连接测试", "接口未返回有效的模型响应")
        }
        val elapsedMs = ((System.nanoTime() - startMs) / 1_000_000L).coerceAtLeast(1L)
        return TestResult(model = returnedModel, elapsedMs = elapsedMs)
    }

    suspend fun probeReachable(config: DirectVisionConfig): Boolean {
        val clean = config.normalized()
        validateConfig(clean)
        val endpoint = resolveModelsUrl(clean.baseUrl)
        val probeClient = httpClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url(endpoint)
            .get()
            .header("Authorization", "Bearer ${clean.apiKey}")
            .header("Accept", "application/json")
            .build()

        val reply = executeRequest(probeClient, request, phase = "连接探测")
        return when {
            reply.code in 200..299 || reply.code == 404 || reply.code == 405 -> true
            reply.code == 401 || reply.code == 403 -> throw DirectVisionException(
                phase = "连接探测",
                userMessage = "API Key 无效或无模型权限（HTTP ${reply.code}）",
                httpStatus = reply.code,
                retryable = false,
            )
            reply.code == 429 -> throw DirectVisionException(
                phase = "连接探测",
                userMessage = "API 请求限流或额度不足（429）",
                httpStatus = 429,
                retryable = true,
                rateLimited = true,
                retryAfterMs = parseRetryAfterMs(reply.retryAfterHeader),
            )
            else -> throw DirectVisionException(
                phase = "连接探测",
                userMessage = "API 探测失败（HTTP ${reply.code}）",
                httpStatus = reply.code,
                retryable = true,
            )
        }
    }

    private fun validateConfig(config: DirectVisionConfig) {
        if (config.baseUrl.isBlank()) {
            throw DirectVisionException("配置校验", "请填写 API Base URL")
        }
        if (config.apiKey.isBlank()) {
            throw DirectVisionException("配置校验", "请填写 API Key")
        }
        if (config.model.isBlank()) {
            throw DirectVisionException("配置校验", "请填写模型名称")
        }
        parseAndValidateBaseUrl(config.baseUrl)
    }

    internal fun parseAndValidateBaseUrl(baseUrl: String): HttpUrl {
        val trimmed = baseUrl.trim().trimEnd('/')
        val url = trimmed.toHttpUrlOrNull()
            ?: throw DirectVisionException("配置校验", "API Base URL 格式不正确")
        if (url.scheme != "https" && url.scheme != "http") {
            throw DirectVisionException("配置校验", "仅支持 https:// 或私网 http:// 地址")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null
        ) {
            throw DirectVisionException("配置校验", "Base URL 不能包含账号密码、查询参数或锚点")
        }
        if (url.scheme == "http" && !isPrivateOrLocalHost(url.host)) {
            throw DirectVisionException("配置校验", "公网地址必须使用 https://（仅局域网、Tailscale 与本机地址允许 http://）")
        }
        return url
    }

    private suspend fun postJson(
        url: HttpUrl,
        apiKey: String,
        bodyJson: String,
        client: OkHttpClient,
    ): HttpReply {
        val request = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .build()
        return executeRequest(client, request, phase = "云端请求")
    }

    private suspend fun executeRequest(
        client: OkHttpClient,
        request: Request,
        phase: String,
    ): HttpReply = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isActive) return
                    if (call.isCanceled() && e !is SocketTimeoutException && e !is InterruptedIOException) {
                        cont.resumeWithException(CancellationException("请求已取消", e))
                        return
                    }
                    cont.resumeWithException(mapNetworkException(e, phase))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val reply = response.use { res ->
                            val rawBody = readBoundedBody(res)
                            HttpReply(
                                code = res.code,
                                body = rawBody,
                                retryAfterHeader = res.header("Retry-After"),
                            )
                        }
                        if (cont.isActive) cont.resume(reply)
                    } catch (e: IOException) {
                        if (cont.isActive) {
                            if (call.isCanceled()) {
                                cont.resumeWithException(CancellationException("请求已取消", e))
                            } else {
                                cont.resumeWithException(mapNetworkException(e, phase))
                            }
                        }
                    }
                }
            },
        )
    }

    private fun readBoundedBody(response: Response): String {
        val body = response.body
        val source = body.source()
        source.request(MAX_RESPONSE_BYTES + 1L)
        if (source.buffer.size > MAX_RESPONSE_BYTES) {
            throw DirectVisionException("云端请求", "API 响应体过大")
        }
        return body.string()
    }

    private fun mapNetworkException(e: IOException, phase: String): DirectVisionException {
        if (e is DirectVisionException) return e
        // Only failures guaranteed to occur BEFORE the server received/charged the request are
        // safe for automatic retry. Read timeouts and mid-flight I/O errors have uncertain
        // server-side completion, so pause instead of risking duplicate billing.
        val safeBeforeSend = e is UnknownHostException ||
            e is ConnectException ||
            e is NoRouteToHostException
        val msg = when (e) {
            is SocketTimeoutException, is InterruptedIOException ->
                "API 响应超时（服务端可能仍在处理，已暂停自动重试避免重复扣费），可开启「关闭混合思考」或降低并发后手动重试"
            is UnknownHostException -> "无法解析 API 域名，请检查网络或 Base URL"
            is ConnectException, is NoRouteToHostException -> "无法连接到 API 服务器，请检查网络与地址"
            is SSLException -> "TLS 证书校验失败，请检查 HTTPS 配置或系统时间"
            else -> "网络传输中断（${e.javaClass.simpleName}，已暂停自动重试避免重复扣费）"
        }
        return DirectVisionException(
            phase = phase,
            userMessage = msg,
            retryable = safeBeforeSend,
            cause = e,
        )
    }

    private fun ensureSuccess(reply: HttpReply) {
        if (reply.code in 200..299) return
        val detail = extractErrorMessage(reply.body)
        when (reply.code) {
            401, 403 -> throw DirectVisionException(
                phase = "云端请求",
                userMessage = "API Key 无效或无模型权限（HTTP ${reply.code}）",
                httpStatus = reply.code,
                retryable = false,
            )
            429 -> {
                val retryAfter = parseRetryAfterMs(reply.retryAfterHeader)
                val suffix = if (detail.isNotEmpty()) "：$detail" else ""
                throw DirectVisionException(
                    phase = "云端请求",
                    userMessage = "API 请求限流或额度不足（429）$suffix",
                    httpStatus = 429,
                    retryable = false,
                    rateLimited = true,
                    retryAfterMs = retryAfter,
                )
            }
            500 -> throw DirectVisionException(
                phase = "云端请求",
                userMessage = "API 服务端内部错误（HTTP 500）${if (detail.isNotEmpty()) "：$detail" else ""}",
                httpStatus = 500,
                retryable = false,
            )
            502, 503 -> throw DirectVisionException(
                phase = "云端请求",
                userMessage = "API 服务端暂不可用（HTTP ${reply.code}，为避免重复扣费已暂停自动重试）",
                httpStatus = reply.code,
                retryable = false,
            )
            504 -> throw DirectVisionException(
                phase = "云端请求",
                userMessage = "API 网关超时（HTTP 504，服务端可能已扣费，已暂停自动重试）",
                httpStatus = 504,
                retryable = false,
            )
            else -> {
                val suffix = if (detail.isNotEmpty()) "：$detail" else ""
                throw DirectVisionException(
                    phase = "云端请求",
                    userMessage = "HTTP ${reply.code}$suffix",
                    httpStatus = reply.code,
                    retryable = false,
                )
            }
        }
    }

    private data class AssistantContent(
        val text: String,
        val truncated: Boolean,
    )

    private fun parseChatResponseObject(body: String): JsonObject {
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw DirectVisionException("云端请求", "API 返回的不是有效 JSON")
        if (obj.containsKey("error") && !obj.containsKey("choices")) {
            val detail = extractErrorMessage(body)
            throw DirectVisionException(
                phase = "云端请求",
                userMessage = if (detail.isNotEmpty()) "API 返回错误：$detail" else "API 返回错误",
            )
        }
        return obj
    }

    private fun extractAssistantText(body: String): AssistantContent {
        val root = parseChatResponseObject(body)
        val choices = root["choices"] as? JsonArray
        val first = choices?.firstOrNull() as? JsonObject
            ?: throw DirectVisionException("云端请求", "API 响应缺少 choices 字段")
        val finishReason = (first["finish_reason"] as? JsonPrimitive)?.contentOrNull
        val message = first["message"] as? JsonObject
            ?: throw DirectVisionException("云端请求", "API 响应缺少 message 字段")

        val refusal = (message["refusal"] as? JsonPrimitive)?.contentOrNull
        if (!refusal.isNullOrBlank()) {
            throw DirectVisionException("云端请求", "模型未接受本页请求")
        }

        val contentEl = message["content"]
        val text = when (contentEl) {
            is JsonPrimitive -> contentEl.contentOrNull.orEmpty()
            is JsonArray -> buildString {
                for (part in contentEl) {
                    val obj = part as? JsonObject ?: continue
                    val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
                    if (type == null || type == "text" || type == "output_text") {
                        val segment = (obj["text"] as? JsonPrimitive)?.contentOrNull
                        if (!segment.isNullOrEmpty()) append(segment)
                    }
                }
            }
            else -> ""
        }.trim()

        if (text.isEmpty()) {
            if (finishReason == "length") {
                throw DirectVisionException("结果校验", "模型输出被截断（超出最大长度）")
            }
            throw DirectVisionException("云端请求", "云端没有返回译文")
        }
        return AssistantContent(text = text, truncated = finishReason == "length")
    }

    private fun extractTotalTokens(body: String): Long {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return 0L
        val usage = root["usage"] as? JsonObject ?: return 0L
        return (usage["total_tokens"] as? JsonPrimitive)?.longOrNull ?: 0L
    }

    private fun extractErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        val parsed = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val msg = when (val err = parsed?.get("error")) {
            is JsonObject -> (err["message"] as? JsonPrimitive)?.contentOrNull
            is JsonPrimitive -> err.contentOrNull
            else -> (parsed?.get("message") as? JsonPrimitive)?.contentOrNull
        }
        return msg.orEmpty().trim().replace(Regex("\\s+"), " ").take(120)
    }

    private fun parseRetryAfterMs(header: String?): Long? {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seconds = raw.toLongOrNull() ?: return null
        return (seconds.coerceAtLeast(0L)) * 1000L
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024L

        internal fun originKey(baseUrl: String): String? {
            val url = baseUrl.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
            return "${url.scheme.lowercase()}://${url.host.lowercase()}:${url.port}"
        }

        internal fun isPrivateOrLocalHost(host: String): Boolean {
            val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
            val parts = h.split('.')
            if (parts.size != 4) return false
            val octets = IntArray(4)
            for (i in 0..3) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return false
                val v = part.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                octets[i] = v
            }
            val a = octets[0]
            val b = octets[1]
            return when {
                a == 127 -> true // 127.0.0.0/8 loopback
                a == 10 -> true // 10.0.0.0/8 LAN
                a == 172 && b in 16..31 -> true // 172.16.0.0/12 LAN
                a == 192 && b == 168 -> true // 192.168.0.0/16 LAN
                a == 100 && b in 64..127 -> true // 100.64.0.0/10 Tailscale CGNAT
                else -> false
            }
        }

        private val sharedClient: OkHttpClient by lazy { defaultClient() }

        fun defaultClient(): OkHttpClient {
            val dispatcher = Dispatcher().apply {
                maxRequests = 12
                maxRequestsPerHost = 6
            }
            return OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .callTimeout(150, TimeUnit.SECONDS)
                .build()
        }
    }
}
