package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Free, zero-API-key offline manga translation pipeline:
 *   1. Bundled 11 MB ONNX comic detector ([DirectVisionRegionDetector]) locates bubbles/text.
 *   2. Bundled ML Kit Text Recognition (JA / KO / Latin) reads each cropped bubble locally.
 *   3. ML Kit on-device neural Translate (~30 MB one-time language pack) translates to Simplified Chinese.
 *   4. Returns the same JSON schema as Direct Vision so existing caching, typesetting, contour
 *      clipping, and chapter-wide original/translation toggling work identically.
 */
internal object OfflineFreeVisionEngine {

    const val MODEL_ID = "offline-mlkit-v1"
    private const val CROP_PAD_PX = 6
    private const val MIN_OCR_SIDE = 64

    internal data class OcrOutcome(
        val text: String,
        val failed: Boolean = false,
    )

    internal data class OcrLineBox(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(1)
        val height: Int get() = (bottom - top).coerceAtLeast(1)
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    private val recognizerLock = Any()
    @Volatile private var jaRecognizer: TextRecognizer? = null
    @Volatile private var koRecognizer: TextRecognizer? = null
    @Volatile private var latinRecognizer: TextRecognizer? = null

    private val translatorLock = Any()
    private val translators = mutableMapOf<String, Translator>()

    private fun recognizerFor(lang: String): TextRecognizer = synchronized(recognizerLock) {
        when (lang) {
            "ko" -> koRecognizer ?: TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()).also {
                koRecognizer = it
            }
            "en" -> latinRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
                latinRecognizer = it
            }
            else -> jaRecognizer ?: TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()).also {
                jaRecognizer = it
            }
        }
    }

    private fun translatorFor(mlKitSourceLang: String): Translator = synchronized(translatorLock) {
        translators.getOrPut(mlKitSourceLang) {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(mlKitSourceLang)
                .setTargetLanguage(TranslateLanguage.CHINESE)
                .build()
            Translation.getClient(options)
        }
    }

    private fun toMlKitLang(langCode: String): String = when (langCode) {
        "ko" -> TranslateLanguage.KOREAN
        "en" -> TranslateLanguage.ENGLISH
        else -> TranslateLanguage.JAPANESE
    }

    suspend fun translatePage(
        context: Context,
        bitmap: Bitmap,
        imageHash: String,
        sourceLangPref: OfflineSourceLang,
        mangaSourceLang: String,
        leftToRight: Boolean,
        glossaryTerms: List<Pair<String, String>> = emptyList(),
        onPhase: (String) -> Unit = {},
    ): String {
        onPhase("本地找框")
        val detected = DirectVisionRegionDetector.detectOrNull(context, bitmap, leftToRight = leftToRight)
        if (detected == null || detected.regions.isEmpty()) {
            throw DirectVisionException("本地找框", "本页没有识别到可译文字")
        }

        val ocrLang = resolveOcrLanguage(sourceLangPref, mangaSourceLang)
        val recognizer = recognizerFor(ocrLang)

        val recognized = ArrayList<Pair<DetectedBox, String>>(detected.regions.size)
        var ocrErrorCount = 0
        for ((idx, region) in detected.regions.withIndex()) {
            currentCoroutineContext().ensureActive()
            onPhase("离线识别 ${idx + 1}/${detected.regions.size}")
            val outcome = recognizeRegion(bitmap, region, recognizer, ocrLang)
            if (outcome.failed) {
                ocrErrorCount++
                continue
            }
            val text = outcome.text
            if (text.isNotBlank() && !isLikelyNoiseOrSfx(text, region.kind)) {
                recognized.add(region to text)
            }
        }
        if (recognized.isEmpty()) {
            if (ocrErrorCount > 0) {
                throw DirectVisionException("离线识别", "本地 OCR 识别异常，请重试")
            }
            throw DirectVisionException("离线识别", "本页没有识别到可译文字")
        }

        val groups = ArrayList<TranslatedGroup>(recognized.size)
        val downloadedLangs = HashSet<String>()
        for ((idx, pair) in recognized.withIndex()) {
            currentCoroutineContext().ensureActive()
            val (region, src) = pair
            val detectedLang = detectTranslateLang(src, sourceLangPref, mangaSourceLang)
            val mlKitLang = toMlKitLang(detectedLang)
            val translator = translatorFor(mlKitLang)
            if (downloadedLangs.add(mlKitLang)) {
                ensureModelReady(translator, mlKitLang, onPhase)
            }
            onPhase("离线翻译 ${idx + 1}/${recognized.size}")
            val rawZh = try {
                translator.translate(src).awaitTask()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw DirectVisionException("离线翻译", "离线翻译失败：${e.message ?: e.javaClass.simpleName}", cause = e)
            }
            val zh = applyGlossaryHint(normalizeTranslatedText(src, rawZh), src, glossaryTerms)
            if (zh.isBlank()) continue
            groups.add(TranslatedGroup(box = region.box, src = src, zh = zh))
        }
        if (groups.isEmpty()) {
            throw DirectVisionException("离线翻译", "本页没有识别到可译文字")
        }

        return buildOfflineReplyJson(
            imageHash = imageHash,
            regionSource = detected.regionSource,
            groups = groups,
            partial = ocrErrorCount > 0,
        )
    }

    internal data class TranslatedGroup(
        val box: IntArray,
        val src: String,
        val zh: String,
    )

    internal fun buildOfflineReplyJson(
        imageHash: String,
        regionSource: String,
        groups: List<TranslatedGroup>,
        partial: Boolean,
    ): String = Json.encodeToString(
        buildJsonObject {
            put("hash", imageHash)
            put("model", MODEL_ID)
            put("direct", true)
            put("regionSource", regionSource)
            put("partial", partial)
            put(
                "groups",
                buildJsonArray {
                    for (g in groups) {
                        add(
                            buildJsonObject {
                                put("box", buildJsonArray { g.box.forEach { add(it) } })
                                put("src", g.src)
                                put("zh", g.zh)
                            },
                        )
                    }
                },
            )
        },
    )

    internal fun predownloadTargets(lang: OfflineSourceLang): List<Pair<String, String>> = when (lang) {
        OfflineSourceLang.AUTO -> listOf(
            "日→中" to TranslateLanguage.JAPANESE,
            "韩→中" to TranslateLanguage.KOREAN,
            "英→中" to TranslateLanguage.ENGLISH,
        )
        OfflineSourceLang.JAPANESE -> listOf("日→中" to TranslateLanguage.JAPANESE)
        OfflineSourceLang.KOREAN -> listOf("韩→中" to TranslateLanguage.KOREAN)
        OfflineSourceLang.ENGLISH -> listOf("英→中" to TranslateLanguage.ENGLISH)
    }

    suspend fun checkModelStatus(lang: OfflineSourceLang): String {
        val manager = RemoteModelManager.getInstance()
        val targets = predownloadTargets(lang)
        val zhReady = isDownloaded(manager, TranslateLanguage.CHINESE)
        val parts = targets.map { (label, code) ->
            val ok = zhReady && isDownloaded(manager, code)
            label + if (ok) " ✓已就绪" else " ○未下载"
        }
        return "离线语言包：" + parts.joinToString(" · ")
    }

    suspend fun predownloadModels(lang: OfflineSourceLang, onPhase: (String) -> Unit = {}): String {
        val targets = predownloadTargets(lang)
        for ((label, code) in targets) {
            currentCoroutineContext().ensureActive()
            onPhase("正在下载 $label 离线包…")
            ensureModelReady(translatorFor(code), code, onPhase)
        }
        return checkModelStatus(lang)
    }

    private suspend fun isDownloaded(manager: RemoteModelManager, langCode: String): Boolean =
        runCatching {
            manager.isModelDownloaded(TranslateRemoteModel.Builder(langCode).build()).awaitTask()
        }.getOrDefault(false)

    private suspend fun ensureModelReady(
        translator: Translator,
        mlKitLang: String,
        onPhase: (String) -> Unit,
    ) {
        val manager = RemoteModelManager.getInstance()
        val alreadyReady = isDownloaded(manager, mlKitLang) && isDownloaded(manager, TranslateLanguage.CHINESE)
        if (!alreadyReady) {
            onPhase("下载离线语言包（首次约 30MB）")
        }
        val conditions = DownloadConditions.Builder().build()
        try {
            translator.downloadModelIfNeeded(conditions).awaitTask()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw DirectVisionException(
                phase = "下载离线包",
                userMessage = "首次使用免费离线模式需联网下载约 30MB 语言包，当前网络无法连接下载服务；下载完成后即可断网使用",
                cause = e,
            )
        }
    }

    private suspend fun recognizeRegion(
        page: Bitmap,
        region: DetectedBox,
        recognizer: TextRecognizer,
        ocrLang: String,
    ): OcrOutcome {
        val crop = cropRegionBitmap(page, region.box) ?: return OcrOutcome("")
        return try {
            val result = recognizer.process(InputImage.fromBitmap(crop, 0)).awaitTask()
            val lines = ArrayList<OcrLineBox>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val t = line.text.trim()
                    if (t.isEmpty()) continue
                    val rect = line.boundingBox
                    if (rect != null) {
                        lines.add(OcrLineBox(t, rect.left, rect.top, rect.right, rect.bottom))
                    } else {
                        lines.add(OcrLineBox(t, 0, lines.size * 10, 10, (lines.size + 1) * 10))
                    }
                }
            }
            val verticalJapanese = ocrLang == "ja" && isVerticalBubble(region.box, lines)
            OcrOutcome(assembleBubbleLines(lines, verticalJapanese = verticalJapanese), failed = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            OcrOutcome("", failed = true)
        } finally {
            crop.recycle()
        }
    }

    private fun cropRegionBitmap(page: Bitmap, box: IntArray): Bitmap? {
        if (box.size != 4 || page.width <= 0 || page.height <= 0) return null
        val x0 = (box[0] - CROP_PAD_PX).coerceIn(0, page.width - 1)
        val y0 = (box[1] - CROP_PAD_PX).coerceIn(0, page.height - 1)
        val x1 = (box[2] + CROP_PAD_PX).coerceIn(x0 + 1, page.width)
        val y1 = (box[3] + CROP_PAD_PX).coerceIn(y0 + 1, page.height)
        val w = x1 - x0
        val h = y1 - y0
        if (w < 4 || h < 4) return null
        val raw = Bitmap.createBitmap(page, x0, y0, w, h)
        if (minOf(w, h) >= MIN_OCR_SIDE) return raw
        val scale = if (minOf(w, h) < 32) 3 else 2
        val scaled = Bitmap.createScaledBitmap(raw, (w * scale).coerceAtMost(1024), (h * scale).coerceAtMost(1024), true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    internal fun resolveOcrLanguage(pref: OfflineSourceLang, mangaSourceLang: String): String = when (pref) {
        OfflineSourceLang.JAPANESE -> "ja"
        OfflineSourceLang.KOREAN -> "ko"
        OfflineSourceLang.ENGLISH -> "en"
        OfflineSourceLang.AUTO -> {
            val norm = mangaSourceLang.trim().lowercase()
            when {
                norm == "ko" || norm.startsWith("ko-") -> "ko"
                norm == "en" || norm.startsWith("en-") -> "en"
                else -> "ja"
            }
        }
    }

    internal fun isVerticalBubble(box: IntArray, lines: List<OcrLineBox>): Boolean {
        if (lines.isEmpty()) return false
        val tallLines = lines.count { it.height > it.width * 1.15f }
        if (tallLines * 2 >= lines.size && tallLines > 0) return true
        val boxW = (box.getOrElse(2) { 0 } - box.getOrElse(0) { 0 }).coerceAtLeast(1)
        val boxH = (box.getOrElse(3) { 0 } - box.getOrElse(1) { 0 }).coerceAtLeast(1)
        return boxH > boxW * 1.6f && lines.all { it.text.length <= 2 }
    }

    internal fun assembleBubbleLines(lines: List<OcrLineBox>, verticalJapanese: Boolean): String {
        if (lines.isEmpty()) return ""
        val ordered = if (verticalJapanese) {
            lines.sortedWith(compareByDescending<OcrLineBox> { it.centerX }.thenBy { it.centerY })
        } else {
            val avgH = lines.map { it.height }.average().toFloat().coerceAtLeast(8f)
            lines.sortedWith(
                compareBy<OcrLineBox> { (it.top / (avgH * 0.6f)).toInt() }.thenBy { it.left },
            )
        }
        val joined = StringBuilder()
        for ((idx, line) in ordered.withIndex()) {
            val piece = line.text.trim()
            if (piece.isEmpty()) continue
            if (idx > 0 && joined.isNotEmpty()) {
                val prevLast = joined.last()
                val nextFirst = piece.first()
                if (prevLast == '-' && nextFirst.isLetter() && nextFirst.code < 128) {
                    joined.deleteCharAt(joined.lastIndex)
                } else if (needsSpaceBetween(prevLast, nextFirst)) {
                    joined.append(' ')
                }
            }
            joined.append(piece)
        }
        return joined.toString().replace(Regex("\\s{2,}"), " ").trim()
    }

    private fun needsSpaceBetween(a: Char, b: Char): Boolean {
        val aLatin = a.code < 128 && (a.isLetterOrDigit() || a in ",.!?;:")
        val bLatin = b.code < 128 && b.isLetterOrDigit()
        return aLatin && bLatin
    }

    internal fun detectTranslateLang(
        text: String,
        preferred: OfflineSourceLang,
        mangaSourceLang: String,
    ): String {
        if (preferred != OfflineSourceLang.AUTO) return preferred.id
        var hangul = 0
        var kana = 0
        var cjk = 0
        var latin = 0
        for (ch in text) {
            val code = ch.code
            when {
                code in 0xAC00..0xD7AF || code in 0x1100..0x11FF || code in 0x3130..0x318F -> hangul++
                code in 0x3040..0x30FF || code in 0xFF66..0xFF9F -> kana++
                code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF -> cjk++
                ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
            }
        }
        return when {
            hangul > 0 && hangul >= kana -> "ko"
            kana > 0 -> "ja"
            latin >= 3 && cjk == 0 -> "en"
            else -> resolveOcrLanguage(OfflineSourceLang.AUTO, mangaSourceLang)
        }
    }

    internal fun isLikelyNoiseOrSfx(text: String, kind: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true
        val stripped = clean.filterNot { it.isWhitespace() || it in "…・。、！？!?,.;:~～-—_「」『』()（）\"'‘’“”" }
        if (stripped.isEmpty()) return true
        if (kind == DirectVisionRegionDetector.KIND_TEXT_FREE) {
            // Single isolated character on artwork is almost always a stray mark or SFX.
            if (stripped.length == 1 && !stripped[0].isLetter()) return true
            if (stripped.length == 1 && stripped[0].code in 0x3040..0x30FF) return true
            // Short pure katakana on open artwork is typically comic SFX (e.g., ドン / バッ / ゴゴゴ).
            val allKatakana = stripped.all { it.code in 0x30A0..0x30FF || it == 'ー' }
            if (allKatakana && stripped.length <= 5) return true
        }
        return false
    }

    internal fun normalizeTranslatedText(src: String, zh: String): String {
        val cleaned = zh.trim()
            .replace(Regex("\\s+([，。！？；：、…])"), "$1")
            .replace(Regex("([，。！？；：、…])\\s+"), "$1")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        return cleaned.ifEmpty { src.trim() }
    }

    internal fun applyGlossaryHint(zh: String, src: String, terms: List<Pair<String, String>>): String {
        if (terms.isEmpty() || zh.isBlank()) return zh
        var out = zh
        for ((rawSrc, rawTarget) in terms) {
            val s = rawSrc.trim()
            val t = rawTarget.trim()
            if (s.length < 2 || t.isEmpty()) continue
            if (src.contains(s, ignoreCase = true) && out.contains(s, ignoreCase = true)) {
                out = out.replace(s, t, ignoreCase = true)
            }
        }
        return out
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { e ->
            if (cont.isActive) cont.resumeWithException(e)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }
}
