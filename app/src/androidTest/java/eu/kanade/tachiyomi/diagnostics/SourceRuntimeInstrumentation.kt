package eu.kanade.tachiyomi.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class SourceRuntimeInstrumentation : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle()
        if (this.arguments.getString("mode")?.startsWith("translation-") != true) {
            CloudflareInterceptor.reportChallengesWithoutResolving()
        }
        start()
    }

    override fun onStart() {
        if (arguments.getString("mode") == "translation-layout") {
            TranslationLayoutCheck.run(this, legacy = arguments.getString("legacy") == "true")
            return
        }
        if (arguments.getString("mode") == "translation-beta-reader") {
            TranslationReaderMock.run(this, arguments)
            return
        }
        if (arguments.getString("mode") == "translation-reader") {
            MatrixReaderSetup.run(this, arguments.getString("action").orEmpty())
            return
        }
        if (arguments.getString("mode") == "translation-smoke") {
            TranslationSmokeCheck.run(this)
            return
        }
        if (arguments.getString("mode") == "translation-balance") {
            TranslationBalanceCheck.run(this)
            return
        }
        if (arguments.getString("mode") == "translation-n2") {
            TranslationRuntimeCheck.run(this)
            return
        }
        val started = SystemClock.elapsedRealtime()
        val report = JSONObject()
            .put("scope", "ART native source smoke test with existing trust")
            .put("generatedAtEpochMs", System.currentTimeMillis())
        val result = Bundle()
        var code = Activity.RESULT_CANCELED
        // Normally serial. A spare thread allows the next probe to start if an extension
        // ignores cancellation. Never queue more probes behind both occupied workers.
        val workers = ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "manyu-source-probe").apply { isDaemon = true }
        }
        try {
            val ids = selectors("sourceIds").map { it.toLong() }.toSet()
            val names = selectors("sourceNames")
            val packageName = arguments.getString("extensionPackage")?.trim().orEmpty()
            require(packageName.isEmpty() || (ids.isNotEmpty() && names.isEmpty())) {
                "extensionPackage requires exact sourceIds and no sourceNames"
            }
            if (packageName.isNotEmpty()) report.put("requestedPackage", packageName)
            val appReady = CountDownLatch(1)
            // The framework calls Instrumentation.onCreate before Application.onCreate.
            Handler(Looper.getMainLooper()).post { appReady.countDown() }
            if (!appReady.await(30, TimeUnit.SECONDS)) throw ProbeError("Application startup deadline exceeded")
            val app = targetContext.applicationContext as App
            val remainingMs = 30_000 - (SystemClock.elapsedRealtime() - started)
            if (remainingMs <= 0) throw ProbeError("Source discovery deadline exceeded")
            val discovery = workers.submit<List<HttpSource>> {
                runBlocking {
                    withTimeout(remainingMs) {
                        var sources = app.graph.sourceManager.getOnlineSources()
                        while (packageName.isNotEmpty()) {
                            val extension = app.graph.extensionManager.getLoadedExtensions()
                                .singleOrNull { it.pkgName == packageName }
                            val owned = sources.filter { source -> extension?.sources?.any { it === source } == true }
                            if (extension != null && ids.all { id -> owned.any { it.id == id } }) {
                                report.put("loadedPackage", extension.pkgName)
                                    .put("loadedVersionCode", extension.versionCode)
                                    .put("loadedVersionName", extension.versionName)
                                    .put("loadedSignatures", JSONArray(extension.signatures))
                                    .put("loadedIsShared", extension.isShared)
                                sources = owned
                                break
                            }
                            delay(250)
                            sources = app.graph.sourceManager.getOnlineSources()
                        }
                        sources
                    }
                }
            }
            val sources = discovery.get(remainingMs, TimeUnit.MILLISECONDS).sortedBy { it.id }
            report.put("registeredOnlineSources", JSONArray(sources.map { it.identity() }))
            val selected = sources.filter { source ->
                source.id in ids || names.any { it.equals(source.name, ignoreCase = true) }
            }
            val missingIds = ids - selected.map { it.id }.toSet()
            val missingNames = names.filter { name -> selected.none { name.equals(it.name, ignoreCase = true) } }
            report.put("missingSourceIds", JSONArray(missingIds.map { it.toString() }))
            report.put("missingSourceNames", JSONArray(missingNames))
            report.put("discoveryElapsedMs", SystemClock.elapsedRealtime() - started)
            val probes = JSONArray()
            report.put("probes", probes)
            var passed = 0
            if (ids.isEmpty() && names.isEmpty()) report.put("listOnly", true)
            for (source in selected) {
                val probe = Probe(source)
                try {
                    val future = workers.submit {
                        runBlocking { withTimeout(43_000) { probe.run() } }
                    }
                    try {
                        future.get(44, TimeUnit.SECONDS)
                        passed++
                    } finally {
                        future.cancel(true)
                    }
                } catch (error: Exception) {
                    probe.fail(error)
                }
                probes.put(probe.snapshot())
            }
            report.put("passed", passed).put("requestedMatches", selected.size)
            val success = passed == selected.size && missingIds.isEmpty() && missingNames.isEmpty()
            report.put("status", if (success) "ok" else "incomplete")
            if (success) code = Activity.RESULT_OK
        } catch (error: Exception) {
            report.put("status", "error").put("error", errorInfo(error))
        } finally {
            workers.shutdownNow()
            report.put("elapsedMs", SystemClock.elapsedRealtime() - started)
            try {
                val file = AtomicFile(File(targetContext.filesDir, RESULT_FILE))
                val stream = file.startWrite()
                try {
                    stream.write(report.toString(2).toByteArray(Charsets.UTF_8))
                    file.finishWrite(stream)
                } catch (error: Exception) {
                    file.failWrite(stream)
                    throw error
                }
                result.putString("resultFile", "files/$RESULT_FILE")
            } catch (error: Exception) {
                code = Activity.RESULT_CANCELED
                result.putString("writeError", errorInfo(error).toString())
                result.putString("report", report.toString())
            }
            result.putString("status", report.getString("status"))
            result.putInt("passed", report.optInt("passed"))
            finish(code, result)
        }
    }

    private fun selectors(key: String): Set<String> =
        arguments.getString(key).orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
}

private const val RESULT_FILE = "manyu-source-runtime.json"
private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024L
private val excludedChapter = Regex(
    "vip|premium|locked|paid|paywall|收费|收費|付费|付費|会员|會員|锁定|鎖定|预告|預告|番外|特典|附录|附錄|" +
        "公告|特别|特別|外传|外傳|special|preview|extra|trailer|bonus",
    RegexOption.IGNORE_CASE,
)
private val chapterNumber = Regex(
    """^(?:第\s*|(?:chapter|ch\.?|episode|ep\.?)\s*)?(\d+(?:\.\d+)?)\s*(?:[话話回章集期節节]|\b)""",
    RegexOption.IGNORE_CASE,
)

private class Probe(private val source: HttpSource) {
    private val started = SystemClock.elapsedRealtime()
    private val lock = Any()
    private val report = source.identity()
    private val layers = JSONObject()
    private var active = "start"
    private var layerStarted = started
    private var layer = JSONObject()
    private var failed = false

    suspend fun run() {
        val popular = step("popular", source.baseUrl) { data ->
            source.getPopularManga(1).mangas.also { data.put("count", it.size) }
                .firstOrNull { it.title.isNotBlank() && it.url.isNotBlank() }
                ?: throw ProbeError("Popular returned no usable title")
        }
        val manga = step("search", source.baseUrl) { data ->
            data.put("query", popular.title)
            val hits = source.getSearchManga(1, popular.title, source.getFilterList()).mangas
            data.put("count", hits.size)
            val match = hits.firstOrNull { it.url == popular.url }
                ?: hits.filter { it.url.isNotBlank() && it.title.trim().equals(popular.title.trim(), true) }
                    .distinctBy { it.url }.singleOrNull()
                ?: throw ProbeError("Search did not return an unambiguous match")
            data.putUrl("matchedUrl", source.getMangaUrl(match))
            match
        }
        val mangaUrl = source.getMangaUrl(manga)
        step("details", mangaUrl) { data ->
            val details = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
            if (details.title.isBlank()) throw ProbeError("Details returned an empty title")
            data.put("title", details.title)
        }
        val chapter = step("chapters", mangaUrl) { data ->
            val chapters = source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true).chapters
            data.put("count", chapters.size)
            val first = chapters.mapNotNull { candidate ->
                candidate.takeIf { it.url.isNotBlank() && !excludedChapter.containsMatchIn("${it.name} ${it.scanlator.orEmpty()}") }
                    ?.let { normalChapterNumber(it)?.let { number -> candidate to number } }
            }.minByOrNull { it.second }?.first ?: throw ProbeError("No numbered normal chapter found")
            data.put("selectedChapter", first.name).putUrl("selectedUrl", source.getChapterUrl(first))
            first
        }
        val page = step("pages", source.getChapterUrl(chapter)) { data ->
            val pages = source.getPageList(chapter)
            data.put("count", pages.size)
            pages.minByOrNull { it.index } ?: throw ProbeError("Chapter returned no pages")
        }
        val imageUrl = step("imageUrl", page.imageUrl ?: page.url) { data ->
            (page.imageUrl ?: source.getImageUrl(page)).also { data.putUrl("resolvedUrl", it) }
        }
        page.imageUrl = imageUrl
        val bytes = step("image", imageUrl) { data ->
            source.getImage(page).use { response ->
                data.putUrl("responseUrl", response.request.url.toString())
                    .put("httpStatus", response.code)
                    .put("networkResponse", response.networkResponse != null)
                    .put("contentType", response.body.contentType()?.toString())
                runInterruptible {
                    val stream = response.body.source()
                    if (stream.request(MAX_IMAGE_BYTES + 1)) throw ProbeError("Image exceeds 16 MiB")
                    stream.readByteArray()
                }.also { data.put("bytes", it.size) }
            }
        }
        step("decode", imageUrl) { data ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            data.put("width", bounds.outWidth).put("height", bounds.outHeight).put("bytes", bytes.size)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw ProbeError("Unknown or invalid bitmap")
            val options = BitmapFactory.Options().apply {
                while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize.coerceAtLeast(1) > 2048) {
                    inSampleSize = inSampleSize.coerceAtLeast(1) * 2
                }
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                ?: throw ProbeError("Bitmap decode failed")
            try {
                data.put("decodedWidth", bitmap.width).put("decodedHeight", bitmap.height)
            } finally {
                bitmap.recycle()
            }
        }
    }

    private suspend fun <T> step(name: String, url: String, block: suspend (JSONObject) -> T): T {
        currentCoroutineContext().ensureActive()
        val initial = JSONObject().putUrl("url", url)
        synchronized(lock) {
            if (failed) throw CancellationException("Probe deadline exceeded")
            active = name
            layerStarted = SystemClock.elapsedRealtime()
            layer = initial
        }
        // Keep mutable stage data local in case the coordinator times out mid-operation.
        val data = JSONObject(initial.toString())
        try {
            return block(data).also { complete(data.put("status", "ok")) }
        } catch (error: Exception) {
            complete(data.put("status", "error").put("error", errorInfo(error)))
            throw error
        }
    }

    private fun complete(data: JSONObject): Unit = synchronized(lock) {
        if (!failed) layers.put(active, data.put("elapsedMs", SystemClock.elapsedRealtime() - layerStarted))
    }

    fun fail(error: Exception) = synchronized(lock) {
        if (!layers.has(active)) complete(layer.put("status", "error").put("error", errorInfo(error)))
        failed = true
        report.put("status", "error").put("failedLayer", active).put("error", errorInfo(error))
    }

    fun snapshot(): JSONObject = synchronized(lock) {
        if (!failed) report.put("status", "ok")
        JSONObject(report.put("layers", layers).put("elapsedMs", SystemClock.elapsedRealtime() - started).toString())
    }
}

private fun normalChapterNumber(chapter: SChapter): Float? =
    chapter.chapter_number.takeIf { it.isFinite() && it >= 0 }
        ?: chapterNumber.find(chapter.name.trim())?.groupValues?.get(1)?.toFloatOrNull()?.takeIf { it.isFinite() }

private fun HttpSource.identity(): JSONObject = JSONObject()
    .put("sourceId", id.toString())
    .put("name", name)
    .put("language", lang)
    .put("implementation", javaClass.name)

private fun JSONObject.putUrl(key: String, raw: String): JSONObject {
    val url = raw.toHttpUrlOrNull()
    // Strip credentials, query strings and fragments. Do not copy headers or response bodies.
    val value = when {
        url != null -> url.newBuilder().username("").password("").query(null).fragment(null).build().toString()
        raw.startsWith("/") && !raw.startsWith("//") -> raw.substringBefore('?').substringBefore('#')
        else -> ""
    }
    return put(key, value)
}

private class ProbeError(message: String) : IllegalStateException(message)

private fun errorInfo(error: Throwable): JSONObject {
    val cause = if (error is ExecutionException) error.cause ?: error else error
    val info = JSONObject().put("type", cause.javaClass.name)
    when (cause) {
        is ProbeError -> info.put("message", cause.message)
        is HttpException -> info.put("httpStatus", cause.code)
        is TimeoutException -> info.put("message", "Worker deadline exceeded")
        is RejectedExecutionException -> info.put("message", "Both probe workers are still occupied")
    }
    return info
}
