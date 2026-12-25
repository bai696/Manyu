package eu.kanade.tachiyomi.data.translation

import java.io.IOException

internal enum class VisionMode(val id: String) {
    PC_ASSISTANT("pc"),
    DIRECT_API("direct"),
    OFFLINE_FREE("offline"),
    ;

    companion object {
        fun fromId(id: String?): VisionMode = entries.firstOrNull { it.id == id } ?: DIRECT_API
    }
}

internal enum class OfflineSourceLang(val id: String, val label: String) {
    AUTO("auto", "自动识别（日 / 韩 / 英）"),
    JAPANESE("ja", "日漫（日 → 中）"),
    KOREAN("ko", "韩漫（韩 → 中）"),
    ENGLISH("en", "英漫 / 英译韩漫（英 → 中）"),
    ;

    companion object {
        fun fromId(id: String?): OfflineSourceLang = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

internal enum class DirectDetectMode(val id: String) {
    SET_OF_MARK("som"),
    MODEL_BOX("model"),
    ;

    companion object {
        fun fromId(id: String?): DirectDetectMode = entries.firstOrNull { it.id == id } ?: SET_OF_MARK
    }
}

internal enum class DirectCoordMode(val id: String) {
    NORM_1000("norm1000"),
    PIXEL("pixel"),
    ;

    companion object {
        fun fromId(id: String?): DirectCoordMode = entries.firstOrNull { it.id == id } ?: NORM_1000
    }
}

internal data class DirectVisionConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val detectMode: DirectDetectMode = DirectDetectMode.SET_OF_MARK,
    val coordMode: DirectCoordMode = DirectCoordMode.NORM_1000,
    val disableThinking: Boolean = true,
    val concurrency: Int = DEFAULT_CONCURRENCY,
) {
    val isReady: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()

    fun normalized(): DirectVisionConfig = copy(
        baseUrl = baseUrl.trim().trimEnd('/'),
        apiKey = apiKey.trim(),
        model = model.trim(),
        concurrency = concurrency.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY),
    )

    companion object {
        const val MIN_CONCURRENCY = 1
        const val MAX_CONCURRENCY = 6
        const val DEFAULT_CONCURRENCY = 2

        /**
         * Only reuse [savedKey] when [currentBaseUrl] points to the exact same origin
         * (scheme + host + port) as [savedBaseUrl]. Prevents silently leaking a saved
         * provider's API key to a newly entered relay/endpoint.
         */
        fun resolveEffectiveApiKey(
            enteredKey: String,
            savedKey: String,
            savedBaseUrl: String,
            currentBaseUrl: String,
        ): String {
            val typed = enteredKey.trim()
            if (typed.isNotEmpty()) return typed
            if (savedKey.isBlank()) return ""
            val savedOrigin = DirectVisionClient.originKey(savedBaseUrl) ?: return ""
            val currentOrigin = DirectVisionClient.originKey(currentBaseUrl) ?: return ""
            return if (savedOrigin == currentOrigin) savedKey else ""
        }
    }
}

internal sealed interface VisionTarget {
    data class PcAssistant(val host: String, val pin: String) : VisionTarget
    data class DirectApi(val config: DirectVisionConfig) : VisionTarget
    data class OfflineFree(val sourceLang: OfflineSourceLang = OfflineSourceLang.AUTO) : VisionTarget
}

internal class DirectVisionException(
    val phase: String,
    val userMessage: String,
    val httpStatus: Int = 0,
    val retryable: Boolean = false,
    val rateLimited: Boolean = false,
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
) : IOException(userMessage, cause)
