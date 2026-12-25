// SPDX-License-Identifier: GPL-3.0-only
package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Process
import android.os.SystemClock
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import li.joye.yakuyomi.engine.BubbleMask
import li.joye.yakuyomi.engine.EngineConfig
import li.joye.yakuyomi.engine.ModelDownloader
import li.joye.yakuyomi.engine.ModelProgress
import li.joye.manyu.overlay.FontMetrics
import li.joye.manyu.overlay.OverlayRegion
import li.joye.manyu.overlay.Quad
import li.joye.manyu.overlay.Typesetter
import li.joye.yakuyomi.engine.ModelSet
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.TranslatorConfig
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.Yakuyomi
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

internal class ManyuTranslation(
    context: Context,
    private val storage: File = File(context.noBackupFilesDir, "manyu-translation"),
    private val settings: SharedPreferences = context.getSharedPreferences("manyu_translation", Context.MODE_PRIVATE),
    private val renderIndex: ManyuRenderIndex = sharedRenderIndex(storage),
) {
    private val app = context.applicationContext
    private val profiles = MangaTranslationProfiles(app)
    private val modelsDir = File(storage, "models")
    private val cacheDir = File(storage, "pages")

    /** 韩文 OCR：PaddleOCR PP-OCRv5 Korean rec（ONNX）+ 11,949 字字典；只在韩漫源时加载。 */
    private val koreanOcrModel: ByteArray? by lazy {
        runCatching {
            app.assets.open("manyu-translation/korean/rec.onnx").use { it.readBytes() }
        }.getOrNull()
    }

    private val koreanOcrDict: List<String>? by lazy {
        runCatching {
            app.assets.open("manyu-translation/korean/dict.txt").bufferedReader().use { r ->
                r.readLines().mapIndexed { i, line -> if (i == 0) line.removePrefix("\uFEFF") else line }
            }
        }.getOrNull()
    }

    /** 排版字体：打包的 Noto Sans SC，确保简中字形齐全、风格统一。 */
    private val renderTypeface: Typeface? by lazy {
        runCatching {
            Typeface.Builder(app.assets, FONT_ASSET)
                .setFontVariationSettings("'wght' 600")
                .setWeight(600)
                .build()
        }.getOrNull()
    }

    private val manifest by lazy {
        app.assets.open("manyu-translation/models.json").bufferedReader().use {
            ModelDownloader.parseManifest(it.readText())
        }
    }

    val supported: Boolean
        get() = Process.is64Bit() && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

    data class Configuration(
        val custom: Boolean,
        val model: String,
        val endpoint: String,
        val prefetchChapters: Int,
        val unknownSourceLanguage: String = "",
    )

    fun configuration() = Configuration(
        settings.getBoolean("custom", false),
        settings.getString("model", null) ?: "deepseek-v4-flash",
        settings.getString("endpoint", null) ?: DEEPSEEK_ENDPOINT,
        settings.getInt("prefetch_chapters", 2).coerceIn(0, MAX_PREFETCH_CHAPTERS),
        settings.getString("unknown_source_language", "").orEmpty().takeIf { it in listOf("ja", "ko") }.orEmpty(),
    )

    fun forgetLegacyKey() { settings.edit().remove("encrypted_key").apply() }

    fun hasKey(): Boolean = settings.contains("encrypted_key")

    fun save(config: Configuration, replacementKey: String, forgetKey: Boolean): Boolean {
        if (config.model.isBlank()) return false
        val endpoint = if (config.custom) config.endpoint.toHttpUrlOrNull() else DEEPSEEK_ENDPOINT.toHttpUrlOrNull()
        if (endpoint == null || !endpoint.isHttps || endpoint.username.isNotEmpty() ||
            endpoint.password.isNotEmpty() || endpoint.query != null || endpoint.fragment != null
        ) return false
        val previous = configuration()
        val endpointChanged = endpoint.toString() != previous.endpoint || config.custom != previous.custom
        val encrypted = replacementKey.trim().takeIf(String::isNotEmpty)?.let {
            SecretCipher.encrypt(it) ?: return false
        }
        val editor = settings.edit()
            .putBoolean("custom", config.custom)
            .putString("model", config.model.trim())
            .putString("endpoint", endpoint.toString())
            .putInt("prefetch_chapters", config.prefetchChapters.coerceIn(0, MAX_PREFETCH_CHAPTERS))
            .putString("unknown_source_language", config.unknownSourceLanguage)
        if (encrypted != null) editor.putString("encrypted_key", encrypted)
        else if (forgetKey || endpointChanged) editor.remove("encrypted_key")
        editor.apply()
        return true
    }

    fun modelsReady(): Boolean = manifest.all { File(modelsDir, it.name).length() == it.size }

    suspend fun downloadModels(onProgress: (ModelProgress) -> Unit) = modelLock.withLock {
        require(supported)
        ModelDownloader.ensure(manifest, modelsDir, onProgress)
    }

    suspend fun cacheBytes(): Long = withContext(Dispatchers.IO) {
        cacheDir.listFiles().orEmpty().sumOf(File::length)
    }

    suspend fun clearCache(): Boolean = withContext(Dispatchers.IO) {
        renderIndex.clear()
    }

    internal fun missingRequirement(): String? = when {
        !supported -> "此设备不支持 ARM64 翻译引擎"
        !modelsReady() -> "请先到设置中的 AI 漫画翻译下载模型"
        !hasKey() -> "请先到设置中的 AI 漫画翻译填写 API Key"
        else -> null
    }

    internal fun createEngine(
        config: Configuration,
        language: String,
        profile: MangaTranslationProfile = MangaTranslationProfile(),
    ): TranslationEngine {
        val secret = SecretCipher.decrypt(settings.getString("encrypted_key", null).orEmpty())
        check(!secret.isNullOrBlank())
        val files = manifest.map { File(modelsDir, it.name) }
        val models = checkNotNull(ModelSet.resolve(files.map { it.name to it.path }))
        val alphabet = app.assets.open("models/alphabet-all-v5.txt").bufferedReader().use { it.readLines() }
        return Yakuyomi.create(
            models,
            alphabet,
            secret,
            EngineConfig(
                render = RenderConfig(fitBubbles = true, fontScale = 1f, overlayOnly = true),
                translator = TranslatorConfig(
                    provider = if (config.custom) "custom_openai" else "deepseek",
                    model = config.model,
                    apiBase = config.endpoint,
                    targetLang = "CHS",
                    toLangName = "Simplified Chinese (简体中文，中国大陆用语)",
                    fromLangName = when {
                        language.startsWith("ja") -> "Japanese"
                        language.startsWith("ko") -> "Korean"
                        else -> "Japanese or Korean, detect from the original text"
                    },
                    sampleSource = JP_SAMPLE_SOURCE,
                    sampleTarget = CHS_SAMPLE_TARGET,
                    glossary = profile.terms,
                    background = profile.background,
                ),
            ),
            renderTypeface,
            language = language,
            koreanModel = if (language.startsWith("ko")) koreanOcrModel else null,
            koreanDict = if (language.startsWith("ko")) koreanOcrDict else null,
        )
    }

    private class Selection(
        val page: ReaderPage,
        val sourceLanguage: String,
        val language: String,
        val config: Configuration,
        val queuedAt: Long = SystemClock.elapsedRealtime(),
    )

    private inner class ReaderSession(
        scope: CoroutineScope,
        private val followingChapters: (ReaderChapter, Int) -> List<ReaderChapter>,
        private val withChapter: suspend (ReaderChapter, suspend (ReaderChapter) -> Unit) -> Unit,
    ) {
        val enabled = MutableStateFlow(settings.getBoolean("reader_enabled", false))
        val message = MutableStateFlow<String?>(null)

        private val requests = MutableStateFlow<Selection?>(null)
        private var selected: Selection? = null
        private val displayed = LinkedHashSet<ReaderPage>()
        private val pageContext = linkedMapOf<String, List<Pair<String, String>>>()

        init {
            scope.launch { runQueue() }
        }

        private suspend fun runQueue() {
            val engines = mutableMapOf<String, TranslationEngine>()
            val engineLock = Mutex()
            try {
                suspend fun engine(request: Selection, backend: String): TranslationEngine = engineLock.withLock {
                    engines.getOrPut(backend) {
                        createEngine(request.config, request.language, profileFor(request.page))
                    }
                }
                ManyuReaderQueue<Selection, String>(
                    key = { pageKey(it.page, backendKey(it.config, it.language, profileFor(it.page))) },
                    foreground = { request, promoted ->
                        val queueMs = SystemClock.elapsedRealtime() - request.queuedAt
                        logcat { "Manyu translation task=foreground queueMs=$queueMs promoted=$promoted" }
                        val backend = backendKey(request.config, request.language, profileFor(request.page))
                        process(request.page, request, backend, publish = true) { engine(request, backend) }
                    },
                    prefetch = { request, setPage ->
                        val backend = backendKey(request.config, request.language, profileFor(request.page))
                        try {
                            prefetchChapters(request, backend, setPage) { engine(request, backend) }
                        } finally {
                            logcat { "Manyu translation task=prefetch stopped" }
                        }
                    },
                    stopping = { job ->
                        val cancelledAt = SystemClock.elapsedRealtime()
                        job.invokeOnCompletion {
                            val elapsed = SystemClock.elapsedRealtime() - cancelledAt
                            logcat { "Manyu translation task=prefetch cancellationMs=$elapsed" }
                        }
                    },
                ).run(requests)

            } finally {
                withContext(Dispatchers.IO + NonCancellable) {
                    engines.values.forEach { it.close() }
                }
            }
        }

        private suspend fun prefetchChapters(
            request: Selection,
            backend: String,
            setPage: (String?) -> Unit,
            engine: suspend () -> TranslationEngine,
        ) {
            suspend fun prefetch(chapter: ReaderChapter, start: Int, publish: Boolean): Boolean {
                for (page in chapter.pages.orEmpty().drop(start)) {
                    if (!isCurrent(request)) return false
                    setPage(pageKey(page, backend))
                    try {
                        if (!process(page, request, backend, publish, engine)) return false
                    } finally {
                        setPage(null)
                    }
                }
                return true
            }

            val chapter = request.page.chapter
            if (!prefetch(chapter, request.page.index + 1, publish = true)) return
            for (next in followingChapters(chapter, request.config.prefetchChapters)) {
                if (!isCurrent(request)) break
                try {
                    var complete = false
                    withChapter(next) { complete = prefetch(it, 0, publish = false) }
                    if (!complete) break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    logcat { "Manyu translation could not load a prefetch chapter" }
                    break
                }
            }
        }

        private suspend fun process(
            page: ReaderPage,
            request: Selection,
            backend: String,
            publish: Boolean,
            engine: suspend () -> TranslationEngine,
        ): Boolean {
            val key = pageKey(page, backend)
            val previous = pageKey(page, backend, page.index - 1)
            val prior = pageContext[previous]
            val started = SystemClock.elapsedRealtime()
            try {
                val result = flights.run(key) {
                    val cached = withContext(Dispatchers.IO) { cachedPage(key) }
                    if (cached != null) return@run cached
                    val original = awaitOriginal(page) ?: return@run null
                    withContext(Dispatchers.IO) {
                        translate(page, original, backend, prior ?: cachedPage(previous)?.context.orEmpty(), engine)
                    }
                }
                if (!isCurrent(request) || result == null) return false
                if (result.context.isNotEmpty()) {
                    pageContext[key] = result.context
                    if (pageContext.size > MAX_DISPLAYED) pageContext.remove(pageContext.keys.first())
                }
                if (publish && result.image != null && withinWindow(page)) show(page, result.image)
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat { "Manyu translation failed: " + e.javaClass.simpleName + ": " + e.message }
                if (page === request.page && isCurrent(request)) message.value = "本页翻译失败，已保留原图"
                return false
            } catch (_: LinkageError) {
                if (page === request.page && isCurrent(request)) message.value = "翻译引擎无法启动，已保留原图"
                return false
            } finally {
                val elapsed = SystemClock.elapsedRealtime() - started
                logcat { "Manyu translation pageElapsedMs=$elapsed foreground=${page === request.page}" }
            }
        }

        private fun isCurrent(request: Selection): Boolean = enabled.value && requests.value === request

        private fun withinWindow(page: ReaderPage): Boolean {
            val current = selected?.page ?: return false
            return page.chapter === current.chapter && kotlin.math.abs(page.index - current.index) <= DISPLAY_WINDOW
        }

        private fun show(page: ReaderPage, file: File) {
            displayed.add(page)
            page.translatedImage.value = file
        }

        private fun clearDisplayedOutsideWindow(clearAll: Boolean = false) {
            val iterator = displayed.iterator()
            while (iterator.hasNext()) {
                val page = iterator.next()
                if (!clearAll && enabled.value && withinWindow(page)) continue
                page.translatedImage.value = null
                // Only a language/config change invalidates the layout. A plain on/off toggle keeps
                // it and just hides it: the plan is memory-only, so nulling it forced a full
                // re-translate and the page showed raw art in the meantime.
                if (clearAll) page.overlayPlan.value = null
                page.overlayVisible.value = false
                iterator.remove()
            }
        }

        private fun publishCachedWindow(request: Selection) {
            val backend = backendKey(request.config, request.language, profileFor(request.page))
            request.page.chapter.pages.orEmpty().filter(::withinWindow).forEach { page ->
                renderIndex.lookup(pageKey(page, backend), RENDER_REVISION)?.let { show(page, it) }
            }
        }

        /** Register every primed image through the same display lifecycle as a new result. */
        fun prime(chapter: ReaderChapter, language: String) {
            if (selected?.page?.chapter !== chapter) {
                val resume = chapter.requestedPage.coerceAtLeast(0)
                (chapter.pages?.getOrNull(resume) ?: chapter.pages?.firstOrNull())?.let { select(it, language) }
            }
        }

        fun select(page: ReaderPage, language: String) {
            val actual = if (page is InsertPage) page.parent else page
            val config = configuration()
            val resolvedLanguage = resolveLanguage(language, config)
            if (selected?.let { it.page === actual && it.language == resolvedLanguage && it.config == config } == true) return
            val languageChanged = selected?.let { it.language != resolvedLanguage || it.config != config } == true
            val request = Selection(actual, language, resolvedLanguage, config)
            selected = request
            clearDisplayedOutsideWindow(clearAll = languageChanged)
            if (enabled.value) {
                requests.value = request
                publishCachedWindow(request)
            }
        }

        fun toggle() {
            if (enabled.value) {
                enabled.value = false
                requests.value = null
                settings.edit().putBoolean("reader_enabled", false).apply()
                clearDisplayedOutsideWindow()
            } else {
                val error = missingRequirement()
                if (error != null) {
                    message.value = error
                    return
                }
                enabled.value = true
                settings.edit().putBoolean("reader_enabled", true).apply()
                selected?.page?.chapter?.pages.orEmpty().filter(::withinWindow).forEach {
                    it.overlayVisible.value = true
                }
                selected?.let {
                    val config = configuration()
                    val request = Selection(it.page, it.sourceLanguage, resolveLanguage(it.sourceLanguage, config), config)
                    selected = request
                    requests.value = request
                    publishCachedWindow(request)
                }
            }
        }

        private suspend fun awaitOriginal(page: ReaderPage): (() -> InputStream)? = withTimeoutOrNull(12_000) {
            coroutineScope {
                val loader = page.chapter.pageLoader ?: return@coroutineScope null
                if (page.status is Page.State.Error) loader.retryPage(page)
                val loading = if (page.status != Page.State.Ready) {
                    launch(Dispatchers.IO) { loader.loadForTranslation(page) }
                } else {
                    null
                }
                try {
                    val terminal = page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                    if (terminal == Page.State.Ready) page.stream else null
                } finally {
                    loading?.cancel()
                }
            }
        }
    }


    internal data class CachedTranslation(val image: File?, val context: List<Pair<String, String>> = emptyList())

    private fun cachedPage(key: String): CachedTranslation? {
        val image = renderIndex.lookup(key, RENDER_REVISION) ?: return null
        val materials = ManyuPageMaterials(cacheDir, image.name.substringBefore("-$RENDER_REVISION.jpg"))
        return CachedTranslation(image, materials.context())
    }

    internal suspend fun translate(
        page: ReaderPage,
        original: () -> InputStream,
        backend: String,
        context: List<Pair<String, String>>,
        engine: suspend () -> TranslationEngine,
    ): CachedTranslation? {
        val generation = renderIndex.generation()
        val originalHash = original().use { stream ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65_536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val size = stream.read(buffer)
                if (size == -1) break
                digest.update(buffer, 0, size)
            }
            digest.digest().hex()
        }
        val chapter = page.chapter.chapter
        val key = pageKey(page, backend)
        val imageKey = "${chapter.mangaId}:${chapter.id}:${page.index}:$originalHash"
        val filename = digest("$imageKey:$backend:$TEXT_REVISION")
        val ocr = if (backend.substringAfterLast(':').startsWith("ko")) "ppocrv5-onnx" else "ctc-ncnn"
        val material = ManyuPageMaterials(
            cacheDir,
            filename,
            ManyuPageMaterials.Identity(
                originalHash,
                TEXT_REVISION,
                "yakuyomi/dbnet-ncnn/$ocr",
                digest(backend),
                chapter.mangaId,
            ),
        )
        val destination = File(cacheDir, "$filename-$RENDER_REVISION.jpg")
        // Empty results are cached with the engine revision that produced them; a new
        // engine/backend revision re-tries instead of being blocked forever by a marker.
        val engineRevision = TEXT_REVISION + ":" + digest(backend)
        val emptyMarker = File(cacheDir, "$filename.ocr-empty.json")
        val deferredMarker = File(cacheDir, "$filename.deferred.json")
        if (destination.isCompleteJpeg()) {
            logcat { "Manyu translation cache hit" }
            publishCachedOverlay(page, material, destination)
            renderIndex.record(key, destination, generation)
            return CachedTranslation(destination, material.context())
        }

        val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        original().use { BitmapFactory.decodeStream(it, null, dimensions) }
        when (val verdict = PageSizeCap.check(dimensions.outWidth, dimensions.outHeight)) {
            PageSizeCap.Verdict.Ok -> Unit
            is PageSizeCap.Verdict.TooLarge -> {
                // Deferred, not "translated": the page stays eligible for a later run that
                // raises the cap or downsamples. The queue must continue past this page.
                writeMarker(
                    deferredMarker,
                    JSONObject()
                        .put("status", "deferred")
                        .put("width", verdict.width)
                        .put("height", verdict.height)
                        .put("reason", PageSizeCap.tooLargeReason(verdict.width, verdict.height))
                        .put("recordedAt", System.currentTimeMillis()),
                )
                logcat { "Manyu translation deferred: " + PageSizeCap.tooLargeReason(verdict.width, verdict.height) }
                return CachedTranslation(null)
            }
            PageSizeCap.Verdict.Unreadable -> return null
        }
        currentCoroutineContext().ensureActive()
        val bitmap = original().use { BitmapFactory.decodeStream(it) } ?: return null
        try {
            if (OVERLAY_ONLY) {
                // Region JSON is enough for the overlay; decoding the full-page mask PNG
                // here used to add a 10-20 MB bitmap per page for nothing.
                val document = material.document()
                if (document != null && document.regions.isNotEmpty()) {
                    publishFromDocument(page, bitmap, document)
                    return CachedTranslation(null, material.context())
                }
            }
            val saved = material.read(bitmap.width, bitmap.height)
            if (saved != null) {
                publishOverlayRegions(page, bitmap, saved.regions, saved.recognizedRegions)
                try {
                    val image = engine().renderCached(bitmap, saved)
                    if (image == null) {
                        logcat { "Manyu translation kept original using cached text (0 API calls)" }
                        return CachedTranslation(null, material.context())
                    }
                    try {
                        if (!publishRender(destination, image, key, generation)) return null
                        emptyMarker.delete()
                        deferredMarker.delete()
                    } finally {
                        image.recycle()
                    }
                } finally {
                    saved.mask.recycle()
                }
                logcat { "Manyu translation rendered from cached text (0 API calls)" }
                return CachedTranslation(destination, material.context())
            }

            if (shouldSkipEmpty(emptyMarker, engineRevision)) return CachedTranslation(null)
            var analysisCommitted = false
            var superseded = false
            val result = engine().translatePage(bitmap, context) { analysis ->
                currentCoroutineContext().ensureActive()
                val accepted = material.write(analysis) { commit -> renderIndex.commitIfCurrent(generation, commit) }
                analysisCommitted = accepted
                superseded = !accepted
                if (accepted) logcat { "Manyu translation committed analysis before layout" }
                accepted
            }
            return when (result) {
                is PageResult.Translated -> try {
                    currentCoroutineContext().ensureActive()
                    if (!publishRender(destination, result.page, key, generation)) return null
                    emptyMarker.delete()
                    deferredMarker.delete()
                    result.analysis?.let {
                        publishOverlayRegions(page, bitmap, it.regions, it.recognizedRegions)
                    }
                    val stats = result.stats
                    logcat {
                        "Manyu translation elapsed=${stats.wallMs}ms ocr=${stats.ocrMs}ms " +
                            "llm=${stats.translateMs}ms erase=${stats.inpaintMs}ms " +
                            "lines=${stats.lines} promptTokens=${stats.promptTokens} completionTokens=${stats.completionTokens}"
                    }
                    CachedTranslation(destination, material.context())
                } finally {
                    if (result.page !== bitmap) result.page.recycle()
                    result.analysis?.mask?.recycle()
                }
                is PageResult.Skipped -> try {
                    // Overlay mode can end as Skipped *after* the analysis is already
                    // committed. Publishing here is what makes the very first paint show
                    // the overlay instead of waiting for the next visit to hit the cache.
                    if (analysisCommitted) {
                        material.document()?.let { document ->
                            if (document.regions.isNotEmpty()) {
                                publishFromDocument(page, bitmap, document)
                            }
                        }
                    }
                    if (!analysisCommitted && result.stats.lines == 0) {
                        renderIndex.commitIfCurrent(generation) {
                            cacheDir.mkdirs()
                            writeMarker(
                                emptyMarker,
                                JSONObject()
                                    .put("emptyAt", System.currentTimeMillis())
                                    .put("engineRevision", engineRevision),
                            )
                        }
                    }
                    CachedTranslation(null, if (analysisCommitted) material.context() else emptyList())
                } finally {
                    result.analysis?.mask?.recycle()
                }
                is PageResult.Failed -> if (superseded) null else error(result.reason)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun publishRender(file: File, bitmap: Bitmap, key: String, generation: Long): Boolean {
        currentCoroutineContext().ensureActive()
        val staged = file.stageWrite { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
        try {
            currentCoroutineContext().ensureActive()
            if (!renderIndex.commitIfCurrent(generation) { staged.moveAtomicallyTo(file) }) return false
            renderIndex.record(key, file, generation)
            return true
        } finally {
            staged.delete()
        }
    }

    private fun backendKey(config: Configuration, language: String, profile: MangaTranslationProfile): String =
        "${config.custom}:${config.endpoint}:${config.model}:$language:${profile.revision}"

    /** 这一页所属作品的用户设定；读失败一律当空白，不影响旧行为。 */
    private fun profileFor(page: ReaderPage): MangaTranslationProfile =
        runCatching { profiles.load(page.chapter.chapter.mangaId) }.getOrDefault(MangaTranslationProfile())

    private fun resolveLanguage(source: String, config: Configuration): String =
        if (source in setOf("", "other", "all") && config.unknownSourceLanguage.isNotEmpty()) {
            config.unknownSourceLanguage
        } else {
            source
        }

    private fun pageKey(page: ReaderPage, backend: String, index: Int = page.index): String {
        val chapter = page.chapter.chapter
        return digest("${chapter.mangaId}:${chapter.id}:${chapter.url}:${chapter.dateUpload}:$index:$backend:$TEXT_REVISION")
    }

    /** Build the same DrawPlan the host preview uses, from persisted materials (cache hit). */
    private fun publishCachedOverlay(page: ReaderPage, material: ManyuPageMaterials, image: File) {
        val document = material.document() ?: return
        if (document.regions.isEmpty()) return
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(image.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
        val inputs = document.regions.mapIndexed { index, record ->
            overlayRegion(index, record.region, record.status, record.reason, 0, null)
        }
        page.overlayVisible.value = true
        page.overlayPlan.value = Typesetter(overlayFonts()).plan(bounds.outWidth, bounds.outHeight, inputs)
    }

    internal fun vision(
        bmp: Bitmap,
        groups: org.json.JSONArray,
        direct: Boolean = false,
    ): li.joye.manyu.overlay.DrawPlan {
        require(groups.length() in 1..DirectVisionStripSlicer.MAX_MERGED_GROUPS)
        val inputs = List(groups.length()) { i ->
            val row = groups.getJSONObject(i)
            val box = row.getJSONArray("box")
            val (l,t,r,b) = List(4) { box.getInt(it).toFloat() }
            require(l>=0 && t>=0 && r<=bmp.width && b<=bmp.height && r-l>=4 && b-t>=4)
            val quad = listOf(l to t, r to t, r to b, l to b).map { li.joye.yakuyomi.engine.Pt(it.first,it.second) }
            val line = li.joye.yakuyomi.engine.TextLine(quad,1f).apply { text = row.getString("src") }
            val region = TextRegion(listOf(line),"h",0f,(l+r)/2,(t+b)/2,r-l,b-t).apply {
                translatedText = row.getString("zh")
                require(translatedText.isNotBlank() && translatedText.length <= 500)
            }
            val fill = bubbleFill(bmp, region)
            val mask = if (minOf(Color.red(fill), Color.green(fill), Color.blue(fill)) >= 225) {
                runCatching { BubbleMask.extract(bmp, region) }.getOrNull()
            } else null
            val contour = mask?.let { m ->
                li.joye.manyu.overlay.BubbleContour(m.top, List(m.height) { offset ->
                    val row = requireNotNull(m.spanAt(m.top + offset))
                    row[0]..row[1]
                })
            }
            overlayRegion(i, region, "placed", null, fill, null).copy(contour = contour)
        }
        val style = visionOverlayStyle(direct, pageWidth = bmp.width)
        return Typesetter(overlayFonts(), style).plan(bmp.width, bmp.height, inputs)
    }

    private fun publishFromDocument(page: ReaderPage, bitmap: Bitmap, document: ManyuPageMaterials.Document) {
        val inputs = document.regions.mapIndexed { index, record ->
            overlayRegion(
                index, record.region, record.status, record.reason,
                bubbleFill(bitmap, record.region), bubbleBox(bitmap, record.region),
            )
        }
        page.overlayVisible.value = true
        page.overlayPlan.value = Typesetter(overlayFonts()).plan(bitmap.width, bitmap.height, inputs)
    }

    private fun publishOverlayRegions(
        page: ReaderPage,
        bitmap: Bitmap,
        placed: List<TextRegion>,
        recognized: List<TextRegion>,
    ) {
        if (bitmap.width <= 0 || bitmap.height <= 0 || recognized.isEmpty()) return
        val kept = placed.toSet()
        val inputs = recognized.mapIndexed { index, region ->
            val status = if (region in kept) "placed" else "untranslated"
            overlayRegion(index, region, status, null, bubbleFill(bitmap, region), bubbleBox(bitmap, region))
        }
        page.overlayVisible.value = true
        page.overlayPlan.value = Typesetter(overlayFonts()).plan(bitmap.width, bitmap.height, inputs)
    }

    /**
     * Median colour of the bubble around a text region: a 3x3 grid at 20%/50%/80% of the
     * box, taken from pixels that look like flat background. Falls back to 0 (paper colour).
     */
    /** Bubble interior for this region, or null when the flood fill does not close. */
    private fun bubbleBox(bitmap: Bitmap, region: TextRegion): li.joye.manyu.overlay.Box? {
        val mask = runCatching { BubbleMask.extract(bitmap, region) }.getOrNull() ?: return null
        if (mask.width < 8 || mask.height < 8) return null
        return li.joye.manyu.overlay.Box(
            mask.left.toFloat(), mask.top.toFloat(),
            mask.right.toFloat(), mask.bottom.toFloat(),
        )
    }

    private fun bubbleFill(bitmap: Bitmap, region: TextRegion): Int {
        val x0 = region.x0.toInt()
        val x1 = region.x1.toInt()
        val y0 = region.y0.toInt()
        val y1 = region.y1.toInt()
        if (bitmap.width <= 0 || bitmap.height <= 0 || x1 - x0 < 6 || y1 - y0 < 6) return 0
        val samples = ArrayList<Int>(36)
        // Sample safely inside the box (12%..88%) so outside gray screentone or box borders
        // do not bias white narration boxes into murky gray cards.
        val grid = intArrayOf(12, 27, 42, 58, 73, 88)
        for (fy in grid) {
            for (fx in grid) {
                val x = (x0 + (x1 - x0) * fx / 100).coerceIn(0, bitmap.width - 1)
                val y = (y0 + (y1 - y0) * fy / 100).coerceIn(0, bitmap.height - 1)
                samples += bitmap.getPixel(x, y)
            }
        }
        return BubbleFillSampler.pick(samples)
    }

    private fun overlayRegion(
        index: Int,
        region: TextRegion,
        status: String,
        reason: String?,
        fillColor: Int,
        bubble: li.joye.manyu.overlay.Box?,
    ): OverlayRegion {
        val quads = region.lines.map { line ->
            Quad(line.quad.map { li.joye.manyu.overlay.Pt(it.x, it.y) })
        }
        return OverlayRegion(
            index = index,
            quads = quads,
            direction = region.direction,
            angle = region.angle,
            cx = region.cx,
            cy = region.cy,
            width = region.boxW,
            height = region.boxH,
            source = region.sourceText,
            target = region.translatedText,
            fillColor = fillColor,
            bubble = bubble,
            backgroundVariance = if (region.onArt) 0.6f else 0f,
            status = status,
            reason = reason,
        )
    }

    /** Android-backed metrics for the overlay engine; sizes are page pixels. */
    private fun overlayFonts(): FontMetrics {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = renderTypeface ?: Typeface.DEFAULT
        }
        return object : FontMetrics {
            override fun advance(text: String, size: Float): Float {
                if (text.isEmpty()) return 0f
                paint.textSize = size
                return paint.measureText(text)
            }

            override fun ascent(size: Float): Float {
                paint.textSize = size
                return paint.fontMetrics.ascent
            }

            override fun descent(size: Float): Float {
                paint.textSize = size
                return paint.fontMetrics.descent
            }
        }
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).hex()

    /** Atomic marker write; callers own the transaction (renderIndex.commitIfCurrent). */
    private fun writeMarker(file: File, value: JSONObject) {
        file.parentFile?.mkdirs()
        val staged = file.stageWrite { it.write(value.toString().toByteArray(Charsets.UTF_8)) }
        staged.moveAtomicallyTo(file)
    }

    /** Empty-result marker is valid only for the revision that produced it. */
    private fun shouldSkipEmpty(file: File, revision: String): Boolean {
        if (!file.isFile) return false
        return runCatching {
            JSONObject(file.readText(Charsets.UTF_8)).optString("engineRevision") == revision
        }.getOrDefault(false)
    }

    companion object {
        private const val TEXT_REVISION = "chs-natural-v11"
        internal const val RENDER_REVISION = "layout-v16-overlay"
        /** The reader paints translations itself; no erase, no baked JPEG. */
        private const val OVERLAY_ONLY = true
        private const val FONT_ASSET = "fonts/NotoSansSC.ttf"
        // few-shot 同时锁定「简体中文」与 <|i|> 逐行格式；空样例时模型常漂回繁体。
        private const val JP_SAMPLE_SOURCE =
            "<|1|>恥ずかしい… 目立ちたくない… 私が消えたい…\n<|2|>きみ… 大丈夫⁉\n<|3|>なんだこいつ 空気読めて ないのか…？"
        private const val CHS_SAMPLE_TARGET =
            "<|1|>好羞耻…我不想引人注目…我想消失掉…\n<|2|>你…没事吧⁉\n<|3|>这家伙是看不懂气氛吗…？"
        private const val DEEPSEEK_ENDPOINT = "https://api.deepseek.com/chat/completions"
        const val MAX_PREFETCH_CHAPTERS = 3
        private const val MAX_DISPLAYED = 32
        private const val DISPLAY_WINDOW = 3
        private val sharedIndexLock = Any()
        private var sharedIndex: ManyuRenderIndex? = null
        private fun sharedRenderIndex(storage: File): ManyuRenderIndex = synchronized(sharedIndexLock) {
            sharedIndex ?: ManyuRenderIndex(File(storage, "pages"), File(storage, "pages-v2.tsv")).also {
                sharedIndex = it
            }
        }
        private val flights = ManyuPageFlights<String, CachedTranslation?>()
        private val modelLock = Mutex()

        internal fun visionOverlayStyle(
            direct: Boolean = false,
            pageWidth: Int = 1000,
        ): li.joye.manyu.overlay.OverlayStyle {
            val minFontPx = if (pageWidth in 1 until 432) {
                (pageWidth / 26f).coerceIn(6f, 18f)
            } else {
                18f
            }
            return li.joye.manyu.overlay.OverlayStyle(
                minFontPx = minFontPx,
                paddingRatio = if (direct) 0.18f else 0.24f,
                minFontScale = 0.48f,
                horizontalLineFactor = 1.18f,
            )
        }
    }
}

/**
 * Pure-Kotlin bubble fill decision (no android.graphics.Bitmap/Color dependency).
 * Picks a paper-light median for standard light bubbles, a dark median for black/dark
 * bubbles (ignoring white text strokes), or a mid-tone median otherwise. Returns 0 when
 * there are too few samples to decide.
 */
internal object BubbleFillSampler {
    private const val MIN_SAMPLES = 10
    private const val DARK_LUMA_MAX = 40
    private const val PAPER_MIN_CHANNEL = 222

    fun pick(samples: List<Int>): Int {
        if (samples.size < MIN_SAMPLES) return 0
        val bright = ArrayList<Int>(samples.size)
        val dark = ArrayList<Int>(samples.size)
        for (px in samples) {
            if (luma(px) > DARK_LUMA_MAX) bright.add(px) else dark.add(px)
        }

        val paper = bright.filter { minOf(red(it), green(it), blue(it)) > PAPER_MIN_CHANNEL }
        if (paper.size >= MIN_SAMPLES) {
            val sorted = paper.sortedBy { red(it) + green(it) + blue(it) }
            return opaqueRgb(sorted[sorted.size / 2])
        }

        if (dark.size >= MIN_SAMPLES && (bright.size < MIN_SAMPLES || dark.size >= bright.size)) {
            return medianRgb(dark)
        }

        if (bright.size >= MIN_SAMPLES) {
            // White narration boxes over gray screentone can have mixed edge gray + pure white
            // interior pixels; if >=25% of bright samples are crisp paper white, keep paper white.
            if (paper.size >= 5 && paper.size * 4 >= bright.size) {
                val sorted = paper.sortedBy { red(it) + green(it) + blue(it) }
                return opaqueRgb(sorted[sorted.size / 2])
            }
            return medianRgb(bright)
        }

        return 0
    }

    fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    fun red(color: Int): Int = (color ushr 16) and 0xFF
    fun green(color: Int): Int = (color ushr 8) and 0xFF
    fun blue(color: Int): Int = color and 0xFF

    private fun opaqueRgb(color: Int): Int = (0xFF shl 24) or (color and 0x00FFFFFF)

    private fun luma(color: Int): Int = (red(color) * 299 + green(color) * 587 + blue(color) * 114) / 1000

    private fun medianRgb(pixels: List<Int>): Int {
        val r = pixels.map(::red).sorted()[pixels.size / 2]
        val g = pixels.map(::green).sorted()[pixels.size / 2]
        val b = pixels.map(::blue).sorted()[pixels.size / 2]
        return rgb(r, g, b)
    }
}
