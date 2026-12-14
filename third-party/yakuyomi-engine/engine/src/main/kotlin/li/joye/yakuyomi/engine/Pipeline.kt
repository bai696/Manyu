package li.joye.yakuyomi.engine

import android.graphics.Bitmap
import android.graphics.Typeface
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.text.Normalizer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 單頁翻譯結果（§11：成功才覆蓋+marker、略過不覆蓋、失敗不覆蓋待重試）。
 * 引擎只回結果，不碰檔案——覆蓋/marker/resume 由呼叫端（下載 worker）依此處理（§3、§12.6）。
 */
sealed interface PageResult {
    /** 成功：可覆蓋原檔 + 寫「已翻譯」marker。 */
    data class Translated(val page: Bitmap, val stats: PageStats, val analysis: PageAnalysis? = null) : PageResult

    /** Keep the original image. Optional analysis can be reused by a later render. */
    data class Skipped(val reason: String, val stats: PageStats, val analysis: PageAnalysis? = null) : PageResult

    /** 出錯（網路/429 重試後仍失敗/例外）：保留原圖、**不標記**、之後可重試。 */
    data class Failed(val reason: String, val httpCode: Int? = null) : PageResult
}

/**
 * 重繪素材（給「最低成本切換去字方法」用）：seg 文字遮罩 + regions（含 quad/角度/onArt/源文/譯文）。
 * 原圖由呼叫端持有（translatePage 的輸入）、去字方法由呼叫端決定，故不在此。
 * 序列化/落地（含 mask 轉文字塞 json）由呼叫端（reader）負責。
 */
data class PageAnalysis(
    val mask: Bitmap,
    val regions: List<TextRegion>,
    val recognizedRegions: List<TextRegion> = regions,
)

/** 逐階段計時與計數（除錯/效能用）。 */
data class PageStats(
    val lines: Int,
    val regions: Int,
    val kept: Int,
    val detectMs: Long,
    val ocrMs: Long,
    val translateMs: Long,
    val inpaintMs: Long,
    val renderMs: Long,
    val wallMs: Long = 0,   // 實際牆鐘時間（去字‖翻譯重疊 ⇒ 通常 < totalMs；省下的＝重疊掉的）
    val promptTokens: Int = 0,      // 本頁 LLM 請求的 prompt token（無 LLM/代理不回＝0）。供統計：用量只記、不計價。
    val completionTokens: Int = 0,  // 本頁 LLM 請求的 completion token。
) {
    /** 各階段純計算時間之和（不含重疊修正）；實際耗時看 [wallMs]。 */
    val totalMs: Long get() = detectMs + ocrMs + translateMs + inpaintMs + renderMs
}

/**
 * 引擎主 pipeline：單頁 偵測→OCR→分群→翻譯→過濾→去字→排版。
 * 順序對齊 manga_translator.py 主流程（§5 順序＝第一層）；orchestration＝第二層。
 *
 * Only regions with usable translations are erased and typeset.
 *
 * 模型由呼叫端建好傳入；本類不碰檔案、不管跨頁批次與 resume。
 * **生命週期**：[close] 會收掉傳入的 detector/ocr/inpainter 的原生 session ——
 * 走 [Yakuyomi.create] 時這三顆由工廠建、歸本 pipeline 所有，`use { }` 即可。
 * 進階：若你注入「想重用、共享」的元件，請自己管生命週期、別呼叫本 [close]（否則會把共享元件一起關掉）。
 */
class Pipeline(
    private val detector: Detector,
    private val ocr: OcrEngine,
    private val translator: Translator?, // null＝不翻譯（純偵測/OCR 除錯用）
    private val inpainter: Inpainter?,
    private val cfg: EngineConfig = EngineConfig(),
    private val typeface: Typeface? = null,
) : TranslationEngine {
    private val nativeLock = Mutex()

    override suspend fun translatePage(
        page: Bitmap,
        context: List<Pair<String, String>>,
        commitAnalysis: suspend (PageAnalysis) -> Boolean,
    ): PageResult = coroutineScope {
        val started = System.currentTimeMillis()
        // 长条图（韩漫/网漫）必须分块检测：DBNet 会把长边缩到 1024，整条 1080x5888
        // 缩完只剩 188px 宽，字全丢。detectTiled 内部对普通页直接退回 detect()。
        val detection = nativeLock.withLock { detector.detectTiled(page) }
        val detectMs = System.currentTimeMillis() - started
        var keepMask = false
        try {
            val lines = detection.lines
            if (lines.isEmpty()) {
                return@coroutineScope PageResult.Skipped("No text", PageStats(0, 0, 0, detectMs, 0, 0, 0, 0))
            }

            val ocrStarted = System.currentTimeMillis()
            nativeLock.withLock { ocr.recognize(page, lines) }
            val regions = Grouping.group(lines).filter { it.sourceText.isNotBlank() }
            val ocrMs = System.currentTimeMillis() - ocrStarted
            if (regions.isEmpty()) {
                return@coroutineScope PageResult.Skipped(
                    "No recognized text",
                    PageStats(lines.size, 0, 0, detectMs, ocrMs, 0, 0, 0),
                )
            }

            ensureActive()
            val translateStarted = System.currentTimeMillis()
            val llm = translator as? LlmTranslator
            val response = llm?.translateDetailed(regions.map { it.sourceText }, context)
            val targets = response?.translations ?: translator?.translate(regions.map { it.sourceText })
            val translateMs = System.currentTimeMillis() - translateStarted
            val filled = targets?.toMutableList() ?: MutableList(regions.size) { "" }
            if (translator != null) {
                // A short or partly-empty batch must not silently drop a sentence: retry the
                // gaps once, in one request, before falling back to the original text.
                val gaps = regions.indices.filter { !usableTranslation(filled.getOrNull(it)) }
                if (gaps.isNotEmpty() && gaps.size < regions.size) {
                    val retry = runCatching { translator.translate(gaps.map { regions[it].sourceText }) }.getOrNull()
                    if (retry != null) {
                        gaps.forEachIndexed { slot, regionIndex ->
                            retry.getOrNull(slot)?.let { if (usableTranslation(it)) filled[regionIndex] = it }
                        }
                    }
                }
            }
            regions.forEachIndexed { index, region ->
                region.translatedText = cleanTranslation(filled.getOrNull(index).orEmpty())
                if (translator == null) region.translatedText = region.sourceText
                // Last resort: show the source rather than an empty box. It is still text the
                // reader can read, and the page-level status says it was not translated.
                if (region.translatedText.isBlank()) region.translatedText = region.sourceText
            }

            val kept = if (translator == null) regions else TextFilter.apply(regions, cfg.translator.filterText)
            val promptTokens = response?.usage?.promptTokens ?: 0
            val completionTokens = response?.usage?.completionTokens ?: 0
            if (response?.error != null) return@coroutineScope PageResult.Failed(response.error, response.statusCode)
            val analysis = PageAnalysis(detection.textMask, kept, regions)
            ensureActive()
            if (!commitAnalysis(analysis)) return@coroutineScope PageResult.Failed("Analysis commit was superseded")
            ensureActive()
            if (cfg.render.overlayOnly) {
                // The reader paints the translation on top of the untouched page, so the
                // erase and typeset stages are pure waste here.
                keepMask = true
                return@coroutineScope PageResult.Skipped(
                    "Overlay only",
                    PageStats(
                        lines.size, regions.size, kept.size, detectMs, ocrMs, translateMs, 0, 0,
                        System.currentTimeMillis() - started, promptTokens, completionTokens,
                    ),
                    analysis,
                )
            }
            if (kept.isEmpty()) {
                return@coroutineScope PageResult.Skipped(
                    "No usable translation",
                    PageStats(
                        lines.size, regions.size, 0, detectMs, ocrMs, translateMs, 0, 0,
                        promptTokens = promptTokens, completionTokens = completionTokens,
                    ),
                )
            }

            val inpaintStarted = System.currentTimeMillis()
            val (output, inpaintMs, renderMs) = if (cfg.render.fitBubbles) {
                val rendered = BubbleTypesetting.render(
                    page, regions, detection.textMask, cfg.render, typeface, kept.toSet(),
                )
                if (rendered.bitmap == null) {
                    keepMask = true
                    return@coroutineScope PageResult.Skipped(
                        "No safely placed bubbles",
                        PageStats(
                            lines.size, regions.size, kept.size, detectMs, ocrMs, translateMs,
                            rendered.eraseMs, rendered.layoutMs,
                            System.currentTimeMillis() - started, promptTokens, completionTokens,
                        ),
                        analysis,
                    )
                }
                val image = rendered.bitmap
                Triple(image, rendered.eraseMs, rendered.layoutMs)
            } else {
                val cleaned = nativeLock.withLock { checkNotNull(inpainter).inpaint(page, kept, detection.textMask) }
                val eraseMs = System.currentTimeMillis() - inpaintStarted
                val renderStarted = System.currentTimeMillis()
                val image = try {
                    ensureActive()
                    Renderer.render(cleaned, kept, cfg.render, typeface)
                } finally {
                    cleaned.recycle()
                }
                Triple(image, eraseMs, System.currentTimeMillis() - renderStarted)
            }
            keepMask = true
            PageResult.Translated(
                output,
                PageStats(
                    lines.size, regions.size, kept.size, detectMs, ocrMs, translateMs, inpaintMs,
                    renderMs,
                    System.currentTimeMillis() - started, promptTokens, completionTokens,
                ),
                analysis,
            )
        } finally {
            if (!keepMask) detection.textMask.recycle()
        }
    }

    override suspend fun renderCached(page: Bitmap, analysis: PageAnalysis): Bitmap? {
        if (cfg.render.overlayOnly) return null
        if (analysis.regions.isEmpty()) return null
        if (cfg.render.fitBubbles) {
            return BubbleTypesetting.render(
                page, analysis.recognizedRegions, analysis.mask, cfg.render, typeface, analysis.regions.toSet(),
            ).bitmap
        }
        val cleaned = nativeLock.withLock { checkNotNull(inpainter).inpaint(page, analysis.regions, analysis.mask) }
        return try {
            Renderer.render(cleaned, analysis.regions, cfg.render, typeface)
        } finally {
            cleaned.recycle()
        }
    }

    private fun usableTranslation(value: String?): Boolean {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return false
        if ('\uFFFD' in text) return false
        return text.any { it.isLetterOrDigit() }
    }

    private fun cleanTranslation(text: String): String {
        // Drop replacement characters and bidi controls per character instead of throwing
        // the whole sentence away: a single bad code point must not lose a line.
        return Normalizer.normalize(text, Normalizer.Form.NFC)
            .filterNot {
                it == '\uFFFD' || (it.isISOControl() && it != '\n') ||
                    it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
            }
            .trim()
    }

    /**
     * 單緒暖機：對 detector / OCR / 去字三個原生 session 各空跑一次推論，完成首次 lazy 初始化。
     * 建構後、放行跨頁併發前呼叫一次（見介面說明）。三者依序（單緒），best-effort（各自 catch）。
     */
    override fun warmUp() {
        EngineTrace.log("warmup.detector.enter")
        detector.warmUp()
        EngineTrace.log("warmup.ocr.enter")
        ocr.warmUp()
        EngineTrace.log("warmup.inpainter.enter")
        inpainter?.warmUp()
        EngineTrace.log("warmup.done")
    }

    /** 釋放 detector/ocr/inpainter 的原生 ONNX session（見類別說明的生命週期注意事項）。 */
    override fun close() {
        runCatching { detector.close() }
        runCatching { ocr.close() }
        inpainter?.let { runCatching { it.close() } }
    }

}
