package eu.kanade.tachiyomi.data.translation

import android.content.Context

internal object DirectVisionStore {
    private const val PREFS_NAME = "vision_direct_api_v1"
    private const val KEY_MODE = "vision_mode"
    private const val KEY_BASE_URL = "direct_base_url"
    private const val KEY_API_KEY_ENC = "direct_api_key_enc"
    private const val KEY_MODEL = "direct_model"
    private const val KEY_DETECT_MODE = "direct_detect_mode"
    private const val KEY_COORD_MODE = "direct_coord_mode"
    private const val KEY_DISABLE_THINKING = "direct_disable_thinking"
    private const val KEY_CONCURRENCY = "direct_concurrency"
    private const val KEY_OFFLINE_LANG = "offline_source_lang"

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadMode(c: Context): VisionMode =
        VisionMode.fromId(prefs(c).getString(KEY_MODE, VisionMode.DIRECT_API.id))

    fun saveMode(c: Context, mode: VisionMode) {
        prefs(c).edit().putString(KEY_MODE, mode.id).apply()
    }

    fun loadOfflineLang(c: Context): OfflineSourceLang =
        OfflineSourceLang.fromId(prefs(c).getString(KEY_OFFLINE_LANG, OfflineSourceLang.AUTO.id))

    fun saveOfflineLang(c: Context, lang: OfflineSourceLang) {
        prefs(c).edit().putString(KEY_OFFLINE_LANG, lang.id).apply()
    }

    fun loadConfig(c: Context): DirectVisionConfig {
        val p = prefs(c)
        val encryptedKey = p.getString(KEY_API_KEY_ENC, "").orEmpty()
        val decryptedKey = if (encryptedKey.isEmpty()) "" else SecretCipher.decrypt(encryptedKey).orEmpty()
        return DirectVisionConfig(
            baseUrl = p.getString(KEY_BASE_URL, "").orEmpty(),
            apiKey = decryptedKey,
            model = p.getString(KEY_MODEL, "").orEmpty(),
            detectMode = DirectDetectMode.fromId(p.getString(KEY_DETECT_MODE, DirectDetectMode.SET_OF_MARK.id)),
            coordMode = DirectCoordMode.fromId(p.getString(KEY_COORD_MODE, DirectCoordMode.NORM_1000.id)),
            disableThinking = p.getBoolean(KEY_DISABLE_THINKING, true),
            concurrency = p.getInt(KEY_CONCURRENCY, DirectVisionConfig.DEFAULT_CONCURRENCY)
                .coerceIn(DirectVisionConfig.MIN_CONCURRENCY, DirectVisionConfig.MAX_CONCURRENCY),
        )
    }

    fun saveConfig(c: Context, config: DirectVisionConfig): Boolean {
        val clean = config.normalized()
        val encrypted = if (clean.apiKey.isEmpty()) {
            ""
        } else {
            SecretCipher.encrypt(clean.apiKey) ?: return false
        }
        return prefs(c).edit()
            .putString(KEY_BASE_URL, clean.baseUrl)
            .putString(KEY_API_KEY_ENC, encrypted)
            .putString(KEY_MODEL, clean.model)
            .putString(KEY_DETECT_MODE, clean.detectMode.id)
            .putString(KEY_COORD_MODE, clean.coordMode.id)
            .putBoolean(KEY_DISABLE_THINKING, clean.disableThinking)
            .putInt(KEY_CONCURRENCY, clean.concurrency)
            .commit()
    }

    fun clearConfig(c: Context): Boolean = prefs(c).edit()
        .remove(KEY_BASE_URL)
        .remove(KEY_API_KEY_ENC)
        .remove(KEY_MODEL)
        .remove(KEY_DETECT_MODE)
        .remove(KEY_COORD_MODE)
        .remove(KEY_DISABLE_THINKING)
        .remove(KEY_CONCURRENCY)
        .commit()
}
