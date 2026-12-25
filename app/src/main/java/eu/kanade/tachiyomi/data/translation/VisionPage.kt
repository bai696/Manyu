package eu.kanade.tachiyomi.data.translation

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.VisionLayer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import android.util.Base64

internal object VisionPage {
    private var host = ""
    private var code = ""
    @Volatile private var model = ""
    @Volatile var capacity = 1
        private set

    private fun durable(context: Context, filename: String): File =
        File(File(context.noBackupFilesDir, "manyu-gpt-pages"), filename)

    private fun local(context: Context, filename: String): File =
        durable(context, filename).takeIf { it.isFile } ?: File(context.cacheDir, filename)

    private fun keep(context: Context, file: File) {
        val dest = durable(context, file.name)
        if (file != dest && !dest.isFile) runCatching {
            dest.writeAtomically { out -> file.inputStream().use { it.copyTo(out) } }
        }
    }

    @Volatile private var paired: Pair<String, String>? = null
    fun connection() = paired

    @Volatile private var currentMode = VisionMode.DIRECT_API
    @Volatile private var directConfig = DirectVisionConfig()
    @Volatile private var directCapacity = DirectVisionConfig.DEFAULT_CONCURRENCY
    @Volatile private var offlineSourceLang = OfflineSourceLang.AUTO

    fun isDirectMode(): Boolean = currentMode == VisionMode.DIRECT_API

    fun isDirectMode(c: Context): Boolean =
        if (loaded) currentMode == VisionMode.DIRECT_API else DirectVisionStore.loadMode(c) == VisionMode.DIRECT_API

    fun activeTarget(): VisionTarget? = when (currentMode) {
        VisionMode.PC_ASSISTANT -> paired?.let { VisionTarget.PcAssistant(it.first, it.second) }
        VisionMode.DIRECT_API -> directConfig.takeIf { it.isReady }?.let { VisionTarget.DirectApi(it) }
        VisionMode.OFFLINE_FREE -> VisionTarget.OfflineFree(offlineSourceLang)
    }

    fun effectiveCapacity(): Int = when (currentMode) {
        VisionMode.PC_ASSISTANT -> capacity
        VisionMode.DIRECT_API -> minOf(directConfig.concurrency, directCapacity)
            .coerceIn(DirectVisionConfig.MIN_CONCURRENCY, DirectVisionConfig.MAX_CONCURRENCY)
        VisionMode.OFFLINE_FREE -> 1
    }

    fun activeModelName(): String = when (currentMode) {
        VisionMode.PC_ASSISTANT -> model
        VisionMode.DIRECT_API -> directConfig.model
        VisionMode.OFFLINE_FREE -> OfflineFreeVisionEngine.MODEL_ID
    }

    class LinkLost(val address: String, val wasSafe: Boolean, cause: Exception) :
        java.io.IOException("电脑离线", cause)

    @Volatile private var recoverable: Pair<String,String>? = null
    suspend fun probe(link: Pair<String,String>): Boolean = withContext(Dispatchers.IO) {
        val result = JSONObject(VisionLink.send(link.first,link.second,"{}"))
        check(result.getBoolean("pong"))
        if (link != paired) return@withContext false
        capacity = result.optInt("parallel",1).coerceIn(1,6)
        model = result.optString("model")
        recoverable = link.takeIf { result.optBoolean("resume82") }
        recoverable == link
    }

    suspend fun probeTarget(target: VisionTarget): Boolean = when (target) {
        is VisionTarget.PcAssistant -> probe(target.host to target.pin)
        is VisionTarget.DirectApi -> withContext(Dispatchers.IO) {
            DirectVisionClient().probeReachable(target.config)
        }
        is VisionTarget.OfflineFree -> true
    }

    @Volatile private var revision = 0L
    @Volatile private var cacheEpoch = 0L
    @Volatile private var loaded = false
    @Volatile private var persisted = false

    @Synchronized private fun restoreDisk(c: Context) {
        if (loaded) return
        runCatching {
            currentMode = DirectVisionStore.loadMode(c)
            val cfg = DirectVisionStore.loadConfig(c)
            directConfig = cfg
            directCapacity = cfg.concurrency
            offlineSourceLang = DirectVisionStore.loadOfflineLang(c)
        }
        try {
            val value = PairVault.read(c)
            if (value != null) {
                val address = value.getString("host")
                val pin = value.getString("pin")
                model = value.optString("model")
                capacity = value.optInt("parallel",1).coerceIn(1,6)
                host = address
                code = pin
                paired = address to pin
                persisted = true
            }
            loaded = true
        } catch (_: Exception) {
            // Keep the file intact if the device keystore is temporarily unavailable.
        }
    }

    @Synchronized fun selectMode(c: Context, mode: VisionMode) {
        if (currentMode == mode) return
        currentMode = mode
        revision++
        runCatching { DirectVisionStore.saveMode(c, mode) }
    }

    @Synchronized fun selectOfflineMode(c: Context, lang: OfflineSourceLang) {
        val changed = currentMode != VisionMode.OFFLINE_FREE || offlineSourceLang != lang
        currentMode = VisionMode.OFFLINE_FREE
        offlineSourceLang = lang
        loaded = true
        if (changed) revision++
        runCatching {
            DirectVisionStore.saveMode(c, VisionMode.OFFLINE_FREE)
            DirectVisionStore.saveOfflineLang(c, lang)
        }
    }

    @Synchronized fun saveDirectConfig(c: Context, config: DirectVisionConfig, activate: Boolean = true): Boolean {
        val clean = config.normalized()
        val ok = runCatching { DirectVisionStore.saveConfig(c, clean) }.getOrDefault(false)
        if (!ok) return false
        directConfig = clean
        directCapacity = clean.concurrency
        if (activate) {
            currentMode = VisionMode.DIRECT_API
            runCatching { DirectVisionStore.saveMode(c, VisionMode.DIRECT_API) }
        }
        revision++
        loaded = true
        return true
    }

    @Synchronized fun clearDirectConfig(c: Context): Boolean {
        revision++
        directConfig = DirectVisionConfig()
        directCapacity = DirectVisionConfig.DEFAULT_CONCURRENCY
        return runCatching { DirectVisionStore.clearConfig(c) }.getOrDefault(false)
    }

    suspend fun restore(c: Context) {
        if (!loaded) withContext(Dispatchers.IO) { restoreDisk(c.applicationContext) }
    }

    @Synchronized private fun remember(c: Context, expected: Long, address: String, pin: String,
        name: String?, width: Int): Boolean {
        if (revision != expected) return false
        if (paired != (address to pin)) {
            model = ""
            capacity = 1
        }
        if (name != null) {
            model = name
            capacity = width.coerceIn(1,6)
        }
        loaded = true
        host = address
        code = pin
        paired = address to pin
        revision++
        persisted = try {
            PairVault.save(c, JSONObject().put("host",address).put("pin",pin)
                .put("model",model).put("parallel",capacity))
            true
        } catch (_: Exception) {
            runCatching { PairVault.clear(c) }
            false
        }
        return true
    }

    @Synchronized private fun forget(c: Context): Boolean {
        revision++
        loaded = true
        paired = null
        recoverable = null
        persisted = false
        host = ""
        code = ""
        model = ""
        capacity = 1
        return runCatching { PairVault.clear(c) }.isSuccess
    }

    private var active: Job? = null
    private fun decodeRawBounds(page: ReaderPage): Pair<Int, Int>? = runCatching {
        val open = page.stream ?: return null
        val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, opt) }
        if (opt.outWidth > 0 && opt.outHeight > 0) opt.outWidth to opt.outHeight else null
    }.getOrNull()

    @Suppress("DEPRECATION")
    private suspend fun translateTallStripDirect(
        a: ReaderActivity,
        page: ReaderPage,
        visionTarget: VisionTarget.DirectApi,
        rawW: Int,
        rawH: Int,
        targetW: Int,
        targetH: Int,
        imageHash: String,
        memoryJson: String?,
        hasMemory: Boolean,
        englishManhwaHint: Boolean,
        automatic: Boolean,
        allowed: () -> Boolean,
        phase: (String) -> Unit,
    ): String? {
        val open = page.stream ?: return null
        val decoder = runCatching {
            open().use { BitmapRegionDecoder.newInstance(it, false) }
        }.getOrNull() ?: return null

        val slices = DirectVisionStripSlicer.planStripSlices(rawW, rawH)
        if (slices.size <= 1) {
            decoder.recycle()
            return null
        }

        val cfg = visionTarget.config
        val sampleSize = if (rawW > 1440) 2 else 1
        val collected = mutableListOf<DirectVisionStripSlicer.SliceReply>()
        var anyRegionsFound = false
        var anyDecodeError = false
        var regionSource = RtDetrComicDetector.SOURCE_ID

        try {
            for ((idx, range) in slices.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (automatic && (!allowed() || activeTarget() != visionTarget)) return null

                val (y0, y1) = range
                val rawSliceH = y1 - y0
                phase("条漫分段 ${idx + 1}/${slices.size}")

                val slicePrep = bitmapGate.withLock {
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val sliceBmp = runCatching {
                        decoder.decodeRegion(Rect(0, y0, rawW, y1), opts)
                    }.getOrNull()
                    if (sliceBmp == null) {
                        anyDecodeError = true
                        return@withLock null
                    }
                    try {
                        val sw = sliceBmp.width
                        val sh = sliceBmp.height
                        val detected = DirectVisionRegionDetector.detectOrNull(a, sliceBmp, leftToRight = true)
                        if (detected != null && detected.regions.isNotEmpty()) {
                            runCatching {
                                val plan = DirectVisionMarkup.planMarkup(sw, sh, detected.regions)
                                val markedJpeg = DirectVisionMarkup.renderMarkedJpeg(sliceBmp, plan)
                                SlicePrepared(markedJpeg, detected.regions, detected.regionSource, sw, sh)
                            }.getOrNull()
                        } else {
                            null
                        }
                    } finally {
                        sliceBmp.recycle()
                    }
                } ?: continue

                anyRegionsFound = true
                regionSource = slicePrep.regionSource
                currentCoroutineContext().ensureActive()
                if (automatic && (!allowed() || activeTarget() != visionTarget)) return null

                val markedBase64 = Base64.encodeToString(slicePrep.markedJpeg, Base64.NO_WRAP)
                val sliceReply = try {
                    DirectVisionClient().translateMarkedPage(
                        config = cfg,
                        markedJpegBase64 = markedBase64,
                        detectedRegions = slicePrep.regions,
                        w = slicePrep.sliceW,
                        h = slicePrep.sliceH,
                        imageHash = imageHash,
                        regionSource = slicePrep.regionSource,
                        memoryJson = memoryJson,
                        onPhase = { p -> phase("条漫 ${idx + 1}/${slices.size} · $p") },
                        englishManhwaHint = englishManhwaHint,
                    )
                } catch (e: DirectVisionException) {
                    if (e.userMessage == "本页没有识别到可译文字") continue else throw e
                }

                collected.add(
                    DirectVisionStripSlicer.SliceReply(
                        y0 = y0,
                        rawSliceH = rawSliceH,
                        sliceW = slicePrep.sliceW,
                        sliceH = slicePrep.sliceH,
                        replyJson = sliceReply,
                    ),
                )
            }
        } finally {
            runCatching { decoder.recycle() }
        }

        if (collected.isEmpty()) {
            if (anyDecodeError && !anyRegionsFound) {
                throw DirectVisionException("条漫解码", "条漫切片解码失败，请重试")
            }
            if (anyRegionsFound) {
                throw DirectVisionException("结果校验", "本页没有识别到可译文字")
            }
            return null
        }

        return DirectVisionStripSlicer.mergeSliceReplies(
            slices = collected,
            rawW = rawW,
            rawH = rawH,
            targetW = targetW,
            targetH = targetH,
            imageHash = imageHash,
            model = cfg.normalized().model,
            regionSource = regionSource,
            hasMemory = hasMemory,
            forcePartial = anyDecodeError,
        )
    }

    @Suppress("DEPRECATION")
    private suspend fun translateTallStripOffline(
        a: ReaderActivity,
        page: ReaderPage,
        visionTarget: VisionTarget.OfflineFree,
        rawW: Int,
        rawH: Int,
        targetW: Int,
        targetH: Int,
        imageHash: String,
        mangaSourceLang: String,
        glossaryTerms: List<Pair<String, String>>,
        automatic: Boolean,
        allowed: () -> Boolean,
        phase: (String) -> Unit,
    ): String? {
        val open = page.stream ?: return null
        val decoder = runCatching {
            open().use { BitmapRegionDecoder.newInstance(it, false) }
        }.getOrNull() ?: return null

        val slices = DirectVisionStripSlicer.planStripSlices(rawW, rawH)
        if (slices.size <= 1) {
            decoder.recycle()
            return null
        }

        val sampleSize = if (rawW > 1440) 2 else 1
        val collected = mutableListOf<DirectVisionStripSlicer.SliceReply>()
        var anyDecodeError = false
        try {
            for ((idx, range) in slices.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (automatic && (!allowed() || activeTarget() != visionTarget)) return null

                val (y0, y1) = range
                val rawSliceH = y1 - y0
                phase("离线条漫 ${idx + 1}/${slices.size}")
                val result = bitmapGate.withLock {
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val sliceBmp = runCatching {
                        decoder.decodeRegion(Rect(0, y0, rawW, y1), opts)
                    }.getOrNull()
                    if (sliceBmp == null) {
                        anyDecodeError = true
                        return@withLock null
                    }
                    try {
                        val sw = sliceBmp.width
                        val sh = sliceBmp.height
                        val sliceReply = try {
                            OfflineFreeVisionEngine.translatePage(
                                context = a,
                                bitmap = sliceBmp,
                                imageHash = imageHash,
                                sourceLangPref = visionTarget.sourceLang,
                                mangaSourceLang = mangaSourceLang,
                                leftToRight = true,
                                glossaryTerms = glossaryTerms,
                                onPhase = { p -> phase("条漫 ${idx + 1}/${slices.size} · $p") },
                            )
                        } catch (e: DirectVisionException) {
                            if (e.userMessage == "本页没有识别到可译文字") null else throw e
                        }
                        sliceReply?.let { Triple(sw, sh, it) }
                    } finally {
                        sliceBmp.recycle()
                    }
                } ?: continue

                collected.add(
                    DirectVisionStripSlicer.SliceReply(
                        y0 = y0,
                        rawSliceH = rawSliceH,
                        sliceW = result.first,
                        sliceH = result.second,
                        replyJson = result.third,
                    ),
                )
            }
        } finally {
            runCatching { decoder.recycle() }
        }

        if (collected.isEmpty()) {
            if (anyDecodeError) {
                throw DirectVisionException("离线条漫", "条漫切片解码失败，请重试")
            }
            throw DirectVisionException("离线翻译", "本页没有识别到可译文字")
        }

        return DirectVisionStripSlicer.mergeSliceReplies(
            slices = collected,
            rawW = rawW,
            rawH = rawH,
            targetW = targetW,
            targetH = targetH,
            imageHash = imageHash,
            model = OfflineFreeVisionEngine.MODEL_ID,
            regionSource = RtDetrComicDetector.SOURCE_ID,
            hasMemory = false,
            forcePartial = anyDecodeError,
        )
    }

    private data class SlicePrepared(
        val markedJpeg: ByteArray,
        val regions: List<DetectedBox>,
        val regionSource: String,
        val sliceW: Int,
        val sliceH: Int,
    )

    private fun decode(page: ReaderPage): Bitmap {
        val open = page.stream ?: error("页面未加载")
        val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it,null,opt) }
        require(opt.outWidth > 0 && opt.outHeight > 0)
        opt.inJustDecodeBounds = false
        while (maxOf(opt.outWidth,opt.outHeight)/opt.inSampleSize.coerceAtLeast(1)>3072 ||
            opt.outWidth.toLong()*opt.outHeight/opt.inSampleSize.coerceAtLeast(1)/opt.inSampleSize.coerceAtLeast(1)>5200000L) {
            opt.inSampleSize = opt.inSampleSize.coerceAtLeast(1)*2
        }
        return open().use { BitmapFactory.decodeStream(it,null,opt) } ?: error("解码失败")
    }

    private fun encode(bmp: Bitmap): Pair<ByteArray, String> {
        val raw = ByteArrayOutputStream().use {
            check(bmp.compress(Bitmap.CompressFormat.JPEG,94,it))
            it.toByteArray()
        }
        require(raw.size <= 6000000)
        val id = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        return raw to id
    }

    private fun selection(context: Context) =
        context.getSharedPreferences("vision_selected_pages", Context.MODE_PRIVATE)

    internal fun slotKey(mangaId: Long, chapterId: Long, pageIndex: Int): String =
        "$mangaId:$chapterId:$pageIndex"

    private fun slot(page: ReaderPage) =
        slotKey(page.chapter.chapter.mangaId, page.chapter.chapter.id, page.index)

    private const val ORIGINAL = "original:"
    private val selectionLock = Any()

    internal fun stripOriginalPrefix(value: String?): String {
        var current = value.orEmpty()
        while (current.startsWith(ORIGINAL)) {
            current = current.removePrefix(ORIGINAL)
        }
        return current
    }

    internal fun markOriginalValue(value: String?): String =
        ORIGINAL + stripOriginalPrefix(value)

    internal fun resumeTranslationValue(value: String?): String? =
        stripOriginalPrefix(value).takeIf { it.isNotBlank() }

    internal fun chapterOriginalUpdates(
        mangaId: Long,
        chapterId: Long,
        pageIndices: List<Int>,
        currentValues: Map<String, String?>,
    ): Map<String, String> {
        if (pageIndices.isEmpty()) return emptyMap()
        val updates = LinkedHashMap<String, String>(pageIndices.size)
        for (index in pageIndices) {
            if (index < 0) continue
            val key = slotKey(mangaId, chapterId, index)
            updates[key] = markOriginalValue(currentValues[key])
        }
        return updates
    }

    internal fun chapterResumeUpdates(
        mangaId: Long,
        chapterId: Long,
        pageIndices: List<Int>,
        currentValues: Map<String, String?>,
    ): Map<String, String?> {
        if (pageIndices.isEmpty()) return emptyMap()
        val updates = LinkedHashMap<String, String?>(pageIndices.size)
        for (index in pageIndices) {
            if (index < 0) continue
            val key = slotKey(mangaId, chapterId, index)
            updates[key] = resumeTranslationValue(currentValues[key])
        }
        return updates
    }

    internal fun isHidden(layer: VisionLayer, storedValue: String?): Boolean =
        layer.original || storedValue?.startsWith(ORIGINAL) == true

    fun showOriginal(context: Context, page: ReaderPage) {
        val prefs = selection(context)
        val key = slot(page)
        val file = prefs.getString(key, null).orEmpty().removePrefix(ORIGINAL)
        prefs.edit().putString(key, ORIGINAL + file).apply()
        page.visionLayer.value = page.visionLayer.value.copy(original = true)
    }

    fun resumeTranslation(context: Context, page: ReaderPage) {
        val prefs = selection(context)
        val key = slot(page)
        val file = prefs.getString(key, null).orEmpty().removePrefix(ORIGINAL)
        val layer = page.visionLayer.value
        prefs.edit().putString(key, file.takeIf { it.isNotBlank() && layer.plan != null }).apply()
        page.visionLayer.value = layer.copy(original = false)
    }

    fun showOriginalChapter(context: Context, chapter: ReaderChapter) {
        showOriginalChapter(selection(context), chapter)
    }

    internal fun showOriginalChapter(prefs: SharedPreferences, chapter: ReaderChapter) {
        val pages = chapter.pages?.filter { it.index >= 0 }.orEmpty()
        if (pages.isEmpty()) return
        val mangaId = chapter.chapter.mangaId
        val chapterId = chapter.chapter.id
        synchronized(selectionLock) {
            val current = pages.associate { page ->
                val key = slotKey(mangaId, chapterId, page.index)
                key to prefs.getString(key, null)
            }
            val updates = chapterOriginalUpdates(
                mangaId = mangaId,
                chapterId = chapterId,
                pageIndices = pages.map { it.index },
                currentValues = current,
            )
            if (updates.isNotEmpty()) {
                val editor = prefs.edit()
                for ((key, value) in updates) {
                    editor.putString(key, value)
                }
                editor.apply()
            }
        }
        for (page in pages) {
            page.visionLayer.update { it.copy(original = true) }
        }
    }

    fun resumeTranslationChapter(context: Context, chapter: ReaderChapter) {
        resumeTranslationChapter(selection(context), chapter)
    }

    internal fun resumeTranslationChapter(prefs: SharedPreferences, chapter: ReaderChapter) {
        val pages = chapter.pages?.filter { it.index >= 0 }.orEmpty()
        if (pages.isEmpty()) return
        val mangaId = chapter.chapter.mangaId
        val chapterId = chapter.chapter.id
        synchronized(selectionLock) {
            val current = pages.associate { page ->
                val key = slotKey(mangaId, chapterId, page.index)
                key to prefs.getString(key, null)
            }
            val updates = chapterResumeUpdates(
                mangaId = mangaId,
                chapterId = chapterId,
                pageIndices = pages.map { it.index },
                currentValues = current,
            )
            if (updates.isNotEmpty()) {
                val editor = prefs.edit()
                for ((key, value) in updates) {
                    if (value == null) editor.remove(key) else editor.putString(key, value)
                }
                editor.apply()
            }
        }
        for (page in pages) {
            page.visionLayer.update { it.copy(original = false) }
        }
    }

    internal data class CacheStats(
        val pageFiles: Int,
        val totalBytes: Long,
    ) {
        fun formatSummary(): String {
            val mb = totalBytes / (1024.0 * 1024.0)
            return if (pageFiles == 0) {
                "本地译文缓存：暂无（清理不会影响固定译名与人物记忆）"
            } else {
                String.format(
                    java.util.Locale.US,
                    "本地译文缓存：%d 页 · %.2f MB（清理保留固定译名与人物记忆）",
                    pageFiles,
                    mb,
                )
            }
        }
    }

    private fun isVisionPageCacheFile(file: File): Boolean =
        file.isFile && file.name.startsWith("vision-") && file.name.endsWith(".json")

    internal fun measureTranslationCache(durableDir: File, cacheDir: File): CacheStats {
        val seen = HashMap<String, Long>()
        for (dir in listOf(durableDir, cacheDir)) {
            dir.listFiles()?.forEach { f ->
                if (isVisionPageCacheFile(f)) {
                    seen.putIfAbsent(f.name, f.length())
                }
            }
        }
        return CacheStats(pageFiles = seen.size, totalBytes = seen.values.sum())
    }

    fun measureTranslationCache(context: Context): CacheStats =
        measureTranslationCache(File(context.noBackupFilesDir, "manyu-gpt-pages"), context.cacheDir)

    internal fun clearTranslationCache(
        durableDir: File,
        cacheDir: File,
        prefs: SharedPreferences,
        mangaId: Long? = null,
    ): Int {
        cacheEpoch++
        var deleted = 0
        if (mangaId == null) {
            for (dir in listOf(durableDir, cacheDir)) {
                dir.listFiles()?.forEach { f ->
                    if (isVisionPageCacheFile(f) && f.delete()) deleted++
                }
            }
            synchronized(selectionLock) {
                prefs.edit().clear().apply()
            }
            return deleted
        }

        val prefix = "$mangaId:"
        val targetFiles = HashSet<String>()
        val otherRefs = HashSet<String>()
        val keysToRemove = ArrayList<String>()
        synchronized(selectionLock) {
            for ((k, v) in prefs.all) {
                val raw = v as? String ?: continue
                val fname = stripOriginalPrefix(raw)
                if (k.startsWith(prefix)) {
                    keysToRemove.add(k)
                    if (fname.isNotBlank() && '/' !in fname) targetFiles.add(fname)
                } else if (fname.isNotBlank() && '/' !in fname) {
                    otherRefs.add(fname)
                }
            }
            if (keysToRemove.isNotEmpty()) {
                val editor = prefs.edit()
                for (k in keysToRemove) editor.remove(k)
                editor.apply()
            }
        }
        val scopedMarkers = listOf(
            "vision-names-v1-$mangaId-",
            "vision-profile-v1-$mangaId-",
        )
        val offlineScopedPattern = Regex("^vision-offline-v1-[a-z]+-$mangaId-.*\\.json$")
        for (dir in listOf(durableDir, cacheDir)) {
            dir.listFiles()?.forEach { f ->
                if (!isVisionPageCacheFile(f)) return@forEach
                val name = f.name
                val belongsToManga = name in targetFiles ||
                    scopedMarkers.any { name.startsWith(it) } ||
                    offlineScopedPattern.matches(name)
                if (belongsToManga && name !in otherRefs && f.delete()) {
                    deleted++
                }
            }
        }
        return deleted
    }

    fun clearTranslationCache(context: Context, mangaId: Long? = null): Int =
        clearTranslationCache(
            durableDir = File(context.noBackupFilesDir, "manyu-gpt-pages"),
            cacheDir = context.cacheDir,
            prefs = selection(context),
            mangaId = mangaId,
        )

    internal fun offlineCacheKey(
        sourceLang: OfflineSourceLang,
        mangaId: Long,
        hasTerms: Boolean,
        visionRevision: String,
    ): String = if (hasTerms) {
        "offline-v1-${sourceLang.id}-$mangaId-$visionRevision"
    } else {
        "offline-v1-${sourceLang.id}"
    }

    internal fun offlineRestorePrefixes(
        mangaId: Long,
        hasTerms: Boolean,
        visionRevision: String,
    ): List<String> = OfflineSourceLang.entries.map { lang ->
        offlineCacheKey(lang, mangaId, hasTerms, visionRevision)
    }

    // Rebuild only a previously selected page. Never send an image or record memory here.
    suspend fun restore(context: Context, page: ReaderPage) {
        if (page.visionLayer.value.plan != null) return
        val app = context.applicationContext
        val key = slot(page)
        try {
            val expected = selection(app).getString(key, null) ?: return
            val initial = VisionLayer(original = expected.startsWith(ORIGINAL))
            if (initial.original) page.visionLayer.compareAndSet(VisionLayer(), initial)
            val (plan, review) = withContext(Dispatchers.IO) {
                val filename = stripOriginalPrefix(expected)
                if (filename.isBlank()) return@withContext null
                val isOfflineCache = filename.startsWith("vision-offline-v1-")
                val mangaId = page.chapter.chapter.mangaId
                val memory = VisionNames(app, mangaId)
                val learning = memory.enabled && !isOfflineCache
                val store = MangaTranslationProfiles(app)
                val profile = store.load(mangaId)
                val hasProfile = !profile.isBlank || profile.characterNotes.isNotBlank()
                val prefixes = if (isOfflineCache) {
                    offlineRestorePrefixes(mangaId, profile.terms.isNotEmpty(), profile.visionRevision)
                } else if (learning) {
                    (listOf(profile.visionRevision) + store.compatible(mangaId)).map { "names-v1-$mangaId-$it" }
                } else {
                    buildList {
                        if (hasProfile) {
                            (listOf(profile.visionRevision) + store.compatible(mangaId)).forEach {
                                add("profile-v1-$mangaId-$it")
                            }
                        }
                        add("v1")
                    }
                }
                if ('/' in filename || prefixes.none { filename.startsWith("vision-$it-") }) return@withContext null
                val file = local(app, filename)
                if (!file.isFile) return@withContext null
                val hit = JSONObject(file.readText())
                if (hit.optBoolean("partial") || (learning && hit.optInt("namesVersion") != 1)) return@withContext null
                val bmp = decode(page)
                try {
                    val id = encode(bmp).second
                    if (prefixes.none { filename == "vision-$it-$id.json" } || hit.optString("hash") != id) return@withContext null
                    val groups = if (learning) memory.displayGroups(hit, profile) else hit.getJSONArray("groups")
                    val direct = if (hit.has("direct")) hit.optBoolean("direct") else (isOfflineCache || isDirectMode(app))
                    val plan = ManyuTranslation(app).vision(bmp, groups, direct = direct)
                    if (plan.cards.isEmpty()) return@withContext null
                    keep(app, file)
                    val review = (hit.optJSONArray("review")?.length() ?: 0) > 0 ||
                        (learning && memory.missingMention(groups, profile))
                    plan to review
                } finally { bmp.recycle() }
            } ?: return
            if (selection(app).getString(key, null) == expected && page.visionLayer.compareAndSet(initial, initial.copy(plan = plan))) {
                (context as? ReaderActivity)?.autoGpt?.review(page, review)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Missing or invalid cache must not prevent the original page from loading.
        }
    }

    fun explain(e: Exception, phase: String): String {
        if (e is DirectVisionException) {
            return "【${e.phase.ifBlank { phase }}】${e.userMessage}"
        }
        val reason = when {
            e.message?.startsWith("重译结果") == true -> e.message.orEmpty()
            e.message=="pair" -> "配对码应为 20 位英文字母或数字 2–7"
            e.message=="ip" || e.message=="lan" -> "只填电脑助手显示的 IPv4 地址，不带端口"
            e.message=="HTTP 403" -> "配对被拒绝，若电脑助手已重启，请长按页面打开电脑 GPT 更新配对码"
            e is java.net.SocketTimeoutException -> "连接或等待超时，检查校园网设备隔离和防火墙"
            e is java.net.ConnectException || e is java.net.NoRouteToHostException -> "无法连到电脑，请检查地址、助手和网络隔离"
            e is java.security.GeneralSecurityException -> "加密验证未通过，请核对配对码"
            e is java.io.IOException && e.message?.startsWith("HTTP ")==true -> e.message
            e.message?.startsWith("GPT 最多") == true || e.message == "请使用自动译名版电脑助手" -> e.message
            else -> e.javaClass.simpleName
        }
        return "【$phase】$reason"
    }

    // Only the same page is serialized. The large bitmap is recycled before network I/O.
    private val pages = mutableMapOf<String, Mutex>()
    private val bitmapGate = Mutex()
    private suspend fun <T> guarded(page: ReaderPage, action: suspend () -> T): T {
        val key = slot(page)
        val gate = pages.getOrPut(key) { Mutex() }
        try { return gate.withLock { action() } }
        finally { if (!gate.isLocked && pages[key] === gate) pages.remove(key) }
    }


    fun hidden(a: ReaderActivity, page: ReaderPage): Boolean =
        isHidden(page.visionLayer.value, selection(a).getString(slot(page), null))

    suspend fun process(
        a: ReaderActivity, page: ReaderPage, target: String, secret: String,
        automatic: Boolean, allowed: () -> Boolean, foreground: Boolean = true,
        fresh: Boolean = false, beforeCommit: suspend () -> Unit = {}, phase: (String) -> Unit,
    ): Boolean = process(
        a, page, VisionTarget.PcAssistant(target, secret),
        automatic, allowed, foreground, fresh, beforeCommit, phase,
    )

    suspend fun process(
        a: ReaderActivity, page: ReaderPage, visionTarget: VisionTarget,
        automatic: Boolean, allowed: () -> Boolean, foreground: Boolean = true,
        fresh: Boolean = false, beforeCommit: suspend () -> Unit = {}, phase: (String) -> Unit,
    ): Boolean = guarded(page) {
        val requestRevision = revision
        val startCacheEpoch = cacheEpoch
        if (automatic && (!allowed() || hidden(a, page) || page.visionLayer.value.plan != null)) return@guarded false
        val mangaId = page.chapter.chapter.mangaId
        val memory = VisionNames(a, mangaId)
        val batch = ChapterMemory(a, mangaId)
        val chapterId = page.chapter.chapter.id
        val last = page.chapter.pages?.lastOrNull()?.index == page.index
        val expectedModel = when (visionTarget) {
            is VisionTarget.PcAssistant -> model
            is VisionTarget.DirectApi -> visionTarget.config.model
            is VisionTarget.OfflineFree -> OfflineFreeVisionEngine.MODEL_ID
        }
        val (plan, cached, savedFile, review) = withContext(Dispatchers.IO) {
            val (encoded, w, h) = bitmapGate.withLock {
                val original = decode(page)
                try { Triple(encode(original), original.width, original.height) } finally { original.recycle() }
            }
            val (raw, id) = encoded
            run {
                val learning = memory.enabled && visionTarget !is VisionTarget.OfflineFree
                val profileStore = MangaTranslationProfiles(a)
                val profile = profileStore.load(mangaId)
                val hasProfile = !profile.isBlank || profile.characterNotes.isNotBlank()
                val directWithProfileOnly = !learning && visionTarget is VisionTarget.DirectApi && hasProfile
                val key = when {
                    visionTarget is VisionTarget.OfflineFree ->
                        offlineCacheKey(visionTarget.sourceLang, mangaId, profile.terms.isNotEmpty(), profile.visionRevision)
                    learning -> "names-v1-$mangaId-${profile.visionRevision}"
                    directWithProfileOnly -> "profile-v1-$mangaId-${profile.visionRevision}"
                    else -> "v1"
                }
                val primary = durable(a,"vision-$key-$id.json")
                var file = local(a, primary.name)
                if (learning && !file.isFile) {
                    file = profileStore.compatible(mangaId).asSequence()
                        .map { local(a, "vision-names-v1-$mangaId-$it-$id.json") }
                        .firstOrNull { it.isFile } ?: primary
                } else if (directWithProfileOnly && !file.isFile) {
                    file = profileStore.compatible(mangaId).asSequence()
                        .map { local(a, "vision-profile-v1-$mangaId-$it-$id.json") }
                        .firstOrNull { it.isFile } ?: primary
                }
                var cached = !fresh && file.isFile
                if (cached) {
                    val hit = runCatching { JSONObject(file.readText()) }.getOrNull()
                    val cachedModel = hit?.optString("model").orEmpty()
                    if (hit == null || hit.optString("hash") != id || hit.optBoolean("partial") || (learning && hit.optInt("namesVersion") != 1) || (expectedModel.isNotEmpty() && cachedModel.isNotEmpty() && cachedModel != expectedModel)) {
                        file = primary
                        cached = false
                    }
                }
                val ticket = File(a.noBackupFilesDir, primary.name + ".request")
                phase(
                    when {
                        cached -> "读取缓存"
                        visionTarget is VisionTarget.DirectApi -> "云端请求"
                        visionTarget is VisionTarget.OfflineFree -> "离线翻译"
                        else -> "电脑通信"
                    },
                )
                val reply = if (cached) JSONObject(file.readText()) else when (visionTarget) {
                    is VisionTarget.PcAssistant -> {
                        val target = visionTarget.host
                        val secret = visionTarget.pin
                        val request = JSONObject().put("w",w).put("h",h)
                            .put("foreground", foreground).put("fresh", fresh)
                            .put("jpeg",Base64.encodeToString(raw,Base64.NO_WRAP))
                        if (learning) request.put("memory", memory.prompt(profile, chapterId, page.index, page.chapter.chapter.chapterNumber.toFloat()))
                        ensureActive()
                        if (automatic && (!allowed() || paired != (target to secret))) return@withContext null
                        val link = target to secret
                        if (automatic && recoverable != link) {
                            try {
                                probe(link)
                            } catch (e: java.io.IOException) {
                                if (e.message?.startsWith("HTTP ") == true) throw e
                                throw LinkLost(target,true,e)
                            }
                            if (!allowed() || paired != link) return@withContext null
                        }
                        val token = if (!fresh && ticket.isFile) ticket.readText() else {
                            java.util.UUID.randomUUID().toString().also { value ->
                                ticket.writeAtomically { it.write(value.toByteArray()) }
                            }
                        }
                        request.put("ticket82",token)
                        try {
                            JSONObject(VisionLink.send(target,secret,request.toString()))
                        } catch (e: java.io.IOException) {
                            if (!automatic || e.message?.startsWith("HTTP ") == true) throw e
                            throw LinkLost(target,recoverable == link,e)
                        }
                    }
                    is VisionTarget.DirectApi -> {
                        val cfg = visionTarget.config
                        val memoryJson = when {
                            learning -> memory.prompt(profile, chapterId, page.index, page.chapter.chapter.chapterNumber.toFloat()).toString()
                            hasProfile -> VisionNames.profilePrompt(profile).toString()
                            else -> null
                        }
                        val sourceLang = runCatching { a.viewModel.state.value.source?.lang.orEmpty() }.getOrDefault("").lowercase()
                        val isEnglishSource = sourceLang == "en" || sourceLang.startsWith("en-")
                        val isKoreanSource = sourceLang == "ko" || sourceLang.startsWith("ko-")
                        val rawBounds = decodeRawBounds(page)
                        val isTallWebtoon = rawBounds != null && DirectVisionStripSlicer.isTallStrip(rawBounds.first, rawBounds.second)
                        val leftToRight = isEnglishSource || isKoreanSource || isTallWebtoon
                        val englishManhwaHint = isEnglishSource || isTallWebtoon

                        ensureActive()
                        if (automatic && (!allowed() || activeTarget() != visionTarget)) return@withContext null

                        val replyText = try {
                            val slicedReply = if (cfg.detectMode == DirectDetectMode.SET_OF_MARK && isTallWebtoon && rawBounds != null) {
                                translateTallStripDirect(
                                    a = a,
                                    page = page,
                                    visionTarget = visionTarget,
                                    rawW = rawBounds.first,
                                    rawH = rawBounds.second,
                                    targetW = w,
                                    targetH = h,
                                    imageHash = id,
                                    memoryJson = memoryJson,
                                    hasMemory = learning,
                                    englishManhwaHint = englishManhwaHint,
                                    automatic = automatic,
                                    allowed = allowed,
                                    phase = phase,
                                )
                            } else {
                                null
                            }

                            if (slicedReply != null) {
                                slicedReply
                            } else {
                                val markedPayload = if (cfg.detectMode == DirectDetectMode.SET_OF_MARK) {
                                    phase("本地检测")
                                    bitmapGate.withLock {
                                        val original = decode(page)
                                        try {
                                            check(original.width == w && original.height == h)
                                            val detected = DirectVisionRegionDetector.detectOrNull(a, original, leftToRight = leftToRight)
                                            if (detected != null && detected.regions.isNotEmpty()) {
                                                runCatching {
                                                    val plan = DirectVisionMarkup.planMarkup(w, h, detected.regions)
                                                    val markedJpeg = DirectVisionMarkup.renderMarkedJpeg(original, plan)
                                                    Triple(markedJpeg, detected.regions, detected.regionSource)
                                                }.getOrNull()
                                            } else {
                                                null
                                            }
                                        } finally {
                                            original.recycle()
                                        }
                                    }
                                } else {
                                    null
                                }

                                ensureActive()
                                if (automatic && (!allowed() || activeTarget() != visionTarget)) return@withContext null

                                if (markedPayload != null) {
                                    val (markedJpeg, detectedRegions, regionSource) = markedPayload
                                    val markedBase64 = Base64.encodeToString(markedJpeg, Base64.NO_WRAP)
                                    DirectVisionClient().translateMarkedPage(
                                        config = cfg,
                                        markedJpegBase64 = markedBase64,
                                        detectedRegions = detectedRegions,
                                        w = w,
                                        h = h,
                                        imageHash = id,
                                        regionSource = regionSource,
                                        memoryJson = memoryJson,
                                        onPhase = phase,
                                        englishManhwaHint = englishManhwaHint,
                                    )
                                } else {
                                    val jpegBase64 = Base64.encodeToString(raw, Base64.NO_WRAP)
                                    DirectVisionClient().translatePage(
                                        cfg, jpegBase64, w, h, id, memoryJson, phase,
                                        englishManhwaHint = englishManhwaHint,
                                    )
                                }
                            }
                        } catch (e: DirectVisionException) {
                            when {
                                e.rateLimited -> {
                                    directCapacity = maxOf(DirectVisionConfig.MIN_CONCURRENCY, directCapacity / 2)
                                    throw VisionFailure(e.userMessage)
                                }
                                e.userMessage == "本页没有识别到可译文字" -> throw VisionFailure(e.userMessage)
                                automatic && e.retryable -> throw LinkLost(cfg.baseUrl, true, e)
                                else -> throw e
                            }
                        }
                        JSONObject(replyText)
                    }
                    is VisionTarget.OfflineFree -> {
                        val sourceLang = runCatching { a.viewModel.state.value.source?.lang.orEmpty() }.getOrDefault("").lowercase()
                        val rawBounds = decodeRawBounds(page)
                        val isTallWebtoon = rawBounds != null && DirectVisionStripSlicer.isTallStrip(rawBounds.first, rawBounds.second)
                        val isEnglishOrKorean = visionTarget.sourceLang == OfflineSourceLang.ENGLISH ||
                            visionTarget.sourceLang == OfflineSourceLang.KOREAN ||
                            (visionTarget.sourceLang == OfflineSourceLang.AUTO && (sourceLang == "en" || sourceLang.startsWith("en-") || sourceLang == "ko" || sourceLang.startsWith("ko-")))
                        val leftToRight = isEnglishOrKorean || isTallWebtoon

                        ensureActive()
                        if (automatic && (!allowed() || activeTarget() != visionTarget)) return@withContext null

                        val replyText = try {
                            if (isTallWebtoon && rawBounds != null) {
                                translateTallStripOffline(
                                    a = a,
                                    page = page,
                                    visionTarget = visionTarget,
                                    rawW = rawBounds.first,
                                    rawH = rawBounds.second,
                                    targetW = w,
                                    targetH = h,
                                    imageHash = id,
                                    mangaSourceLang = sourceLang,
                                    glossaryTerms = profile.terms,
                                    automatic = automatic,
                                    allowed = allowed,
                                    phase = phase,
                                )
                            } else {
                                null
                            } ?: bitmapGate.withLock {
                                val original = decode(page)
                                try {
                                    check(original.width == w && original.height == h)
                                    OfflineFreeVisionEngine.translatePage(
                                        context = a,
                                        bitmap = original,
                                        imageHash = id,
                                        sourceLangPref = visionTarget.sourceLang,
                                        mangaSourceLang = sourceLang,
                                        leftToRight = leftToRight,
                                        glossaryTerms = profile.terms,
                                        onPhase = phase,
                                    )
                                } finally {
                                    original.recycle()
                                }
                            }
                        } catch (e: DirectVisionException) {
                            if (e.userMessage == "本页没有识别到可译文字") throw VisionFailure(e.userMessage)
                            throw e
                        }
                        JSONObject(replyText)
                    }
                }
                if (reply.has("error")) {
                    if (reply.optBoolean("limited")) capacity = reply.optInt("parallel", 1).coerceIn(1, 6)
                    throw VisionFailure(reply.getString("error"))
                }
                phase("校验结果")
                require(reply.getString("hash")==id)
                beforeCommit()
                ensureActive()
                phase("本地排版")
                val groups = if (learning) memory.displayGroups(reply, profile) else reply.getJSONArray("groups")
                val isDirect = visionTarget is VisionTarget.DirectApi || visionTarget is VisionTarget.OfflineFree
                val result = bitmapGate.withLock {
                    val image = decode(page)
                    try {
                        check(image.width == w && image.height == h)
                        ManyuTranslation(a).vision(image, groups, direct = isDirect)
                    } finally { image.recycle() }
                }
                check(result.cards.isNotEmpty())
                if (fresh && reply.optBoolean("partial")) error("重译结果不完整，保留原缓存")
                if (learning && reply.optInt("namesVersion") != 1) {
                    error("请使用自动译名版电脑助手")
                }
                val cacheClearedMidFlight = cacheEpoch != startCacheEpoch
                if (!cached && !reply.optBoolean("partial") && !cacheClearedMidFlight) {
                    if (learning) {
                        phase("保存译名")
                        memory.record(reply, profile.terms.toMap())
                    }
                    phase("保存缓存")
                    if (isDirect) reply.put("direct", true)
                    file = primary
                    file.writeAtomically { it.write(reply.toString().toByteArray()) }
                    if (visionTarget is VisionTarget.PcAssistant) ticket.delete()
                } else if (cached && !cacheClearedMidFlight) keep(a, file)
                if (learning && !reply.optBoolean("partial")) {
                    memory.rememberScene(chapterId, page.index, groups, page.chapter.chapter.chapterNumber.toFloat())
                }
                if (visionTarget is VisionTarget.PcAssistant) {
                    if (!cached && !automatic) remember(a,requestRevision,visionTarget.host,visionTarget.pin,reply.optString("model").ifBlank { null },reply.optInt("parallel",capacity))
                }
                if (learning && batch.enabled && !reply.optBoolean("partial")) {
                    // Summaries should inherit the same resolved names as the rendered page.
                    batch.collect(chapterId, page.index, last, JSONObject().put("hash", id).put("groups", groups))
                    batch.resume()
                }
                val review = reply.optBoolean("partial") || (reply.optJSONArray("review")?.length() ?: 0) > 0 ||
                    (learning && memory.missingMention(groups, profile))
                PageResult(result, cached, file.name.takeUnless { reply.optBoolean("partial") || cacheClearedMidFlight }, review)
            }
        } ?: return@guarded false
        if (cacheEpoch != startCacheEpoch) return@guarded cached
        if (automatic && hidden(a, page)) return@guarded cached
        if (savedFile != null) selection(a).edit().putString(slot(page), savedFile).apply()
        page.visionLayer.value = VisionLayer(plan)
        a.autoGpt.review(page, review)
        cached
    }

    private data class PageResult(val plan: li.joye.manyu.overlay.DrawPlan, val cached: Boolean,
        val file: String?, val review: Boolean)

    fun toggleChapterFromBar(a: ReaderActivity, chapter: ReaderChapter, page: ReaderPage) {
        val layer = page.visionLayer.value
        when {
            layer.showing -> {
                showOriginalChapter(a, chapter)
                Toast.makeText(a, "本章已切换为原文，再点可整章恢复", Toast.LENGTH_SHORT).show()
            }
            layer.original || layer.plan != null -> {
                resumeTranslationChapter(a, chapter)
                a.lifecycleScope.launch {
                    if (page.visionLayer.value.plan == null && page.status == Page.State.Ready && page.stream != null) {
                        restore(a, page)
                    }
                    val otherReady = chapter.pages.orEmpty().filter {
                        it != page &&
                            it.status == Page.State.Ready &&
                            it.stream != null &&
                            it.visionLayer.value.plan == null
                    }
                    for (readyPage in otherReady) {
                        restore(a, readyPage)
                    }
                    if (a.isFinishing || a.isDestroyed) return@launch
                    val anyTranslated = chapter.pages.orEmpty().any { it.visionLayer.value.plan != null }
                    if (anyTranslated) {
                        Toast.makeText(a, "本章已恢复译文", Toast.LENGTH_SHORT).show()
                    } else {
                        show(a, page, quick = true)
                    }
                }
            }
            else -> show(a, page, quick = true)
        }
    }

    fun show(a: ReaderActivity, page: ReaderPage, quick: Boolean = false) {
        a.lifecycleScope.launch {
            restore(a)
            if (!a.isFinishing && !a.isDestroyed) showReady(a,page,quick)
        }
    }

    private fun showReady(a: ReaderActivity, page: ReaderPage, quick: Boolean) {
        fun note(s: String) = Toast.makeText(a,s,Toast.LENGTH_LONG).show()
        if (active?.isCompleted == false) {
            note("正在处理上一页，请稍候")
            return
        }
        val mangaId = page.chapter.chapter.mangaId
        val memory = VisionNames(a, mangaId)
        val batch = ChapterMemory(a, mangaId)
        fun translatePc(target: String, secret: String, fresh: Boolean = false) {
            val waiting = AlertDialog.Builder(a).setTitle("电脑 GPT").setMessage("正在读取缓存或翻译本页…")
                .setCancelable(false).setNegativeButton("停止等待") { _,_ -> active?.cancel(); note("已提交的请求可能仍消耗额度") }.show()
            active = a.lifecycleScope.launch {
                var phase = "解码页面"
                try {
                    withContext(Dispatchers.IO) { selectMode(a, VisionMode.PC_ASSISTANT) }
                    val cached = process(a, page, target, secret, false, { true }, fresh = fresh) { phase = it }
                    a.autoGpt.connected()
                    note(if (cached) "已读取 GPT 缓存" else if (persisted) "GPT 翻译完成" else "翻译完成，配对仅本次有效")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VisionFailure) {
                    note("电脑助手返回 ${e.message}，已保留当前页面")
                } catch (e: Exception) {
                    note(explain(e, phase))
                } finally { if (!a.isDestroyed) waiting.dismiss() }
            }
        }
        fun translateDirect(config: DirectVisionConfig, fresh: Boolean = false) {
            val waiting = AlertDialog.Builder(a).setTitle("视觉 API 直连").setMessage("正在读取缓存或直连翻译本页…")
                .setCancelable(false).setNegativeButton("停止等待") { _,_ -> active?.cancel(); note("已提交的请求可能仍消耗额度") }.show()
            active = a.lifecycleScope.launch {
                var phase = "解码页面"
                try {
                    val saved = withContext(Dispatchers.IO) { saveDirectConfig(a, config, activate = true) }
                    val cached = process(
                        a, page, VisionTarget.DirectApi(config.normalized()),
                        false, { true }, fresh = fresh,
                    ) { phase = it }
                    a.autoGpt.connected()
                    note(
                        when {
                            cached -> "已读取本地缓存"
                            saved -> "API 直连翻译完成"
                            else -> "翻译完成，配置仅本次有效"
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VisionFailure) {
                    note("视觉 API 返回 ${e.message}，已保留当前页面")
                } catch (e: Exception) {
                    note(explain(e, phase))
                } finally { if (!a.isDestroyed) waiting.dismiss() }
            }
        }
        fun translateOffline(lang: OfflineSourceLang, fresh: Boolean = false) {
            val waiting = AlertDialog.Builder(a).setTitle("免费离线翻译").setMessage("正在本地识别与离线翻译本页（首次需下载约 30MB 语言包）…")
                .setCancelable(false).setNegativeButton("停止等待") { _, _ -> active?.cancel() }.show()
            active = a.lifecycleScope.launch {
                var phase = "本地找框"
                try {
                    withContext(Dispatchers.IO) { selectOfflineMode(a, lang) }
                    val cached = process(
                        a, page, VisionTarget.OfflineFree(lang),
                        false, { true }, fresh = fresh,
                    ) { p ->
                        phase = p
                        a.runOnUiThread {
                            if (!a.isDestroyed && waiting.isShowing) waiting.setMessage("当前进度：$p")
                        }
                    }
                    a.autoGpt.connected()
                    note(if (cached) "已读取离线缓存" else "离线翻译完成（无需 API）")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VisionFailure) {
                    note("离线翻译提示：${e.message}，已保留当前页面")
                } catch (e: Exception) {
                    note(explain(e, phase))
                } finally { if (!a.isDestroyed) waiting.dismiss() }
            }
        }
        val currentTarget = activeTarget()
        if (quick && currentTarget != null) {
            when (currentTarget) {
                is VisionTarget.PcAssistant -> translatePc(currentTarget.host, currentTarget.pin)
                is VisionTarget.DirectApi -> translateDirect(currentTarget.config)
                is VisionTarget.OfflineFree -> translateOffline(currentTarget.sourceLang)
            }
            return
        }
        val scroll = android.widget.ScrollView(a)
        val form = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(48,8,48,0) }
        scroll.addView(form)

        val directRadio = android.widget.RadioButton(a).apply {
            id = android.view.View.generateViewId()
            text = "直连视觉 API（推荐 · 精翻）"
        }
        val offlineRadio = android.widget.RadioButton(a).apply {
            id = android.view.View.generateViewId()
            text = "免费离线（无需 API · 机翻）"
        }
        val pcRadio = android.widget.RadioButton(a).apply {
            id = android.view.View.generateViewId()
            text = "电脑 GPT 助手"
        }
        val modeGroup = android.widget.RadioGroup(a).apply {
            orientation = android.widget.RadioGroup.VERTICAL
            addView(directRadio)
            addView(offlineRadio)
            addView(pcRadio)
            check(
                when (currentMode) {
                    VisionMode.DIRECT_API -> directRadio.id
                    VisionMode.OFFLINE_FREE -> offlineRadio.id
                    VisionMode.PC_ASSISTANT -> pcRadio.id
                },
            )
        }
        form.addView(modeGroup)

        val currentProfile = MangaTranslationProfiles(a).load(mangaId)
        val hasCurrentProfile = !currentProfile.isBlank || currentProfile.characterNotes.isNotBlank()
        form.addView(android.widget.TextView(a).apply {
            text = when {
                memory.enabled ->
                    "GPT 自动译名已开启 · 随图片发送本作固定译名（${currentProfile.terms.size} 条）、人物备注、背景及已收录译名"
                hasCurrentProfile ->
                    "已载入本作固定译名（${currentProfile.terms.size} 条）与背景 · 直连模式自动带入（如需自动收录新译名请到本作设定开启「GPT 作品记忆」）"
                else ->
                    "本作译名记忆未开启 · 可在漫画详情「本作译名与设定」中填写固定译名或开启自动收录"
            }
        })
        val batchView = if (memory.enabled && batch.enabled) {
            android.widget.TextView(a).also { form.addView(it) }
        } else null

        val pcContainer = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        pcContainer.addView(android.widget.TextView(a).apply {
            text = "配对成功后在本机加密保存。优先读取本机缓存。未命中时将本页发送到配对电脑，由电脑提交给 OpenAI，使用 ChatGPT 套餐额度。仅连接信任的电脑。"
        })
        val ip = EditText(a).apply { hint = "电脑 IPv4 地址"; setText(host); isSingleLine = true }
        val pin = EditText(a).apply {
            hint = "电脑显示的 20 位配对码"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(code)
            isSingleLine = true
        }
        pcContainer.addView(ip); pcContainer.addView(pin)
        val ping = android.widget.Button(a).apply { text = "测试配对（不发图片）" }
        val info = android.widget.TextView(a)
        val clear = android.widget.Button(a).apply { text = "忘记配对" }
        val actions = LinearLayout(a)
        actions.addView(ping)
        actions.addView(clear)
        pcContainer.addView(actions)
        if (persisted) info.text = "已保存配对 · V8.2 助手重启后可直接连接"
        clear.setOnClickListener {
            clear.isEnabled = false
            ping.isEnabled = false
            ip.setText("")
            pin.setText("")
            a.lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { forget(a) }
                a.autoGpt.disconnected()
                info.text = if (ok) "已忘记配对" else "删除失败，请重试"
                clear.isEnabled = true
                ping.isEnabled = true
            }
        }
        pcContainer.addView(info)
        form.addView(pcContainer)

        val directPanel = DirectVisionDialogPanel(
            activity = a,
            initial = directConfig,
            onSaved = {},
            onConnected = { a.autoGpt.connected() },
            onCleared = { a.autoGpt.disconnected() },
        )
        form.addView(directPanel.rootView)

        val offlineContainer = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        offlineContainer.addView(android.widget.TextView(a).apply {
            text = "完全免费、无需 API Key：使用内置气泡检测 + 本地 OCR + 离线翻译（首次自动下载约 30MB 语言包，之后可断网使用）。\n提示：离线版为机翻水平、不含跨话自动译名；如需汉化组级精翻，随时可切回「直连视觉 API」。"
        })
        val offlineLangSpinner = android.widget.Spinner(a).apply {
            adapter = android.widget.ArrayAdapter(
                a,
                android.R.layout.simple_spinner_dropdown_item,
                OfflineSourceLang.entries.map { it.label },
            )
            setSelection(OfflineSourceLang.entries.indexOf(offlineSourceLang).coerceAtLeast(0))
        }
        offlineContainer.addView(offlineLangSpinner)
        val offlineStatusView = android.widget.TextView(a).apply { text = "正在检查离线语言包状态…" }
        val offlineDownloadBtn = android.widget.Button(a).apply { text = "预下载离线语言包" }
        offlineContainer.addView(offlineStatusView)
        offlineContainer.addView(offlineDownloadBtn)
        fun selectedOfflineLang(): OfflineSourceLang =
            OfflineSourceLang.entries.getOrElse(offlineLangSpinner.selectedItemPosition) { OfflineSourceLang.AUTO }
        fun refreshOfflineStatus() {
            val lang = selectedOfflineLang()
            a.lifecycleScope.launch {
                val status = withContext(Dispatchers.IO) { OfflineFreeVisionEngine.checkModelStatus(lang) }
                if (!a.isDestroyed) offlineStatusView.text = status
            }
        }
        offlineLangSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, pos: Int, id: Long) {
                refreshOfflineStatus()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        offlineDownloadBtn.setOnClickListener {
            val lang = selectedOfflineLang()
            offlineDownloadBtn.isEnabled = false
            offlineStatusView.text = "正在下载离线语言包（首次约 30MB）…"
            a.lifecycleScope.launch {
                try {
                    val status = withContext(Dispatchers.IO) {
                        OfflineFreeVisionEngine.predownloadModels(lang) { p ->
                            a.runOnUiThread { if (!a.isDestroyed) offlineStatusView.text = p }
                        }
                    }
                    if (!a.isDestroyed) offlineStatusView.text = status
                } catch (e: Exception) {
                    if (!a.isDestroyed) offlineStatusView.text = explain(e, "下载离线包")
                } finally {
                    if (!a.isDestroyed) offlineDownloadBtn.isEnabled = true
                }
            }
        }
        form.addView(offlineContainer)

        val refresh = android.widget.CheckBox(a).apply { text = "重新翻译本页（跳过缓存）" }
        form.addView(refresh)

        val chapterOriginal = android.widget.Button(a).apply { text = "整章原文" }
        val chapterResume = android.widget.Button(a).apply { text = "整章译文" }
        val chapterActions = LinearLayout(a).apply {
            addView(chapterOriginal)
            addView(chapterResume)
        }
        form.addView(chapterActions)

        val cacheStatsView = android.widget.TextView(a).apply { text = "正在统计本地译文缓存…" }
        val clearMangaCacheBtn = android.widget.Button(a).apply { text = "清本作缓存" }
        val clearAllCacheBtn = android.widget.Button(a).apply { text = "清全部译文缓存" }
        val cacheActions = LinearLayout(a).apply {
            addView(clearMangaCacheBtn)
            addView(clearAllCacheBtn)
        }
        form.addView(cacheStatsView)
        form.addView(cacheActions)

        fun refreshCacheStats() {
            a.lifecycleScope.launch {
                val stats = withContext(Dispatchers.IO) { measureTranslationCache(a) }
                if (!a.isDestroyed) cacheStatsView.text = stats.formatSummary()
            }
        }
        refreshCacheStats()
        fun confirmAndClearCache(targetMangaId: Long?, button: android.widget.Button) {
            val title = if (targetMangaId == null) "确认清理全部译文缓存？" else "确认清理本作译文缓存？"
            val message = if (targetMangaId == null) {
                "将删除所有作品的已缓存页面译文，并停止当前进行中的翻译任务；固定译名与人物记忆会完整保留。"
            } else {
                "将删除当前作品的已缓存页面译文，并停止当前进行中的翻译任务；固定译名与人物记忆会完整保留。"
            }
            AlertDialog.Builder(a)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认清理") { _, _ ->
                    button.isEnabled = false
                    active?.cancel()
                    a.lifecycleScope.launch {
                        val count = withContext(Dispatchers.IO) { clearTranslationCache(a, mangaId = targetMangaId) }
                        page.chapter.pages?.forEach { p -> p.visionLayer.value = VisionLayer() }
                        refreshCacheStats()
                        if (!a.isDestroyed) {
                            val scopeLabel = if (targetMangaId == null) "全部" else "本作"
                            note("已清理${scopeLabel}译文缓存（删除 $count 个文件，已保留固定译名与人物记忆）")
                            button.isEnabled = true
                        }
                    }
                }
                .show()
        }
        clearMangaCacheBtn.setOnClickListener { confirmAndClearCache(mangaId, clearMangaCacheBtn) }
        clearAllCacheBtn.setOnClickListener { confirmAndClearCache(null, clearAllCacheBtn) }

        ping.setOnClickListener {
            val address = ip.text.toString().trim()
            val key = pin.text.toString().filterNot { it.isWhitespace() || it == '-' }.uppercase()
            ping.isEnabled = false
            info.text = "连接中…"
            a.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { selectMode(a, VisionMode.PC_ASSISTANT) }
                    val expected = revision
                    val result = withContext(Dispatchers.IO) { JSONObject(VisionLink.send(address,key,"{}")) }
                    check(result.getBoolean("pong"))
                    val saved = withContext(Dispatchers.IO) {
                        remember(a, expected, address, key, result.getString("model"), result.optInt("parallel",1))
                    }
                    if (!saved || paired != (address to key)) return@launch
                    recoverable = (address to key).takeIf { result.optBoolean("resume82") }
                    if (result.optBoolean("batchV5")) batch.resume()
                    info.text = if (persisted) "配对成功并已保存 · $model · 最多 $capacity 页并发" else "配对成功，但仅本次有效"
                    a.autoGpt.connected()
                } catch (e: Exception) {
                    info.text = explain(e,"配对检测")
                } finally { ping.isEnabled = true }
            }
        }

        val dialog = AlertDialog.Builder(a)
            .setTitle(if (isDirectMode()) "视觉 API 直连 · 第 ${page.number} 页" else "电脑 GPT · 第 ${page.number} 页")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setNeutralButton("显示原文") { _,_ ->
                showOriginal(a, page)
            }
            .setPositiveButton("翻译本页", null)
            .create()

        chapterOriginal.setOnClickListener {
            val chapter = page.chapter
            if (chapter.pages.isNullOrEmpty()) {
                note("本章页面尚未加载")
                return@setOnClickListener
            }
            showOriginalChapter(a, chapter)
            dialog.dismiss()
            note("本章已切换为原文，已保留本地译文缓存")
        }
        chapterResume.setOnClickListener {
            val chapter = page.chapter
            if (chapter.pages.isNullOrEmpty()) {
                note("本章页面尚未加载")
                return@setOnClickListener
            }
            resumeTranslationChapter(a, chapter)
            dialog.dismiss()
            note("本章已恢复译文显示")
            val readyPages = chapter.pages.orEmpty().filter {
                it.status == Page.State.Ready &&
                    it.stream != null &&
                    it.visionLayer.value.plan == null
            }
            if (readyPages.isNotEmpty()) {
                a.lifecycleScope.launch {
                    for (readyPage in readyPages) {
                        restore(a, readyPage)
                    }
                }
            }
        }

        fun syncModeViews() {
            val selectedId = modeGroup.checkedRadioButtonId
            val directSelected = selectedId == directRadio.id
            val offlineSelected = selectedId == offlineRadio.id
            val pcSelected = selectedId == pcRadio.id
            pcContainer.visibility = if (pcSelected) android.view.View.VISIBLE else android.view.View.GONE
            directPanel.rootView.visibility = if (directSelected) android.view.View.VISIBLE else android.view.View.GONE
            offlineContainer.visibility = if (offlineSelected) android.view.View.VISIBLE else android.view.View.GONE
            dialog.setTitle(
                when {
                    directSelected -> "视觉 API 直连 · 第 ${page.number} 页"
                    offlineSelected -> "免费离线翻译 · 第 ${page.number} 页"
                    else -> "电脑 GPT · 第 ${page.number} 页"
                },
            )
            batchView?.text = when {
                directSelected -> "集中记忆 · 直连模式自动跳过"
                offlineSelected -> "集中记忆 · 免费离线模式不启用"
                else -> "集中记忆 · " + batch.status
            }
            if (offlineSelected) refreshOfflineStatus()
        }
        syncModeViews()
        modeGroup.setOnCheckedChangeListener { _, _ -> syncModeViews() }

        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            when (modeGroup.checkedRadioButtonId) {
                directRadio.id -> {
                    val err = directPanel.validateOrError()
                    if (err != null) {
                        directPanel.showError(err)
                        return@setOnClickListener
                    }
                    val cfg = directPanel.readInputConfig()
                    dialog.dismiss()
                    translateDirect(cfg, refresh.isChecked)
                }
                offlineRadio.id -> {
                    val lang = selectedOfflineLang()
                    dialog.dismiss()
                    translateOffline(lang, refresh.isChecked)
                }
                else -> {
                    val host = ip.text.toString().trim()
                    val code = pin.text.toString().filterNot { it.isWhitespace() || it == '-' }.uppercase()
                    dialog.dismiss()
                    translatePc(host, code, refresh.isChecked)
                }
            }
        }
    }
    class VisionFailure(msg: String) : Exception(msg)
}
