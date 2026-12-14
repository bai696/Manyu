package eu.kanade.tachiyomi.diagnostics

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import eu.kanade.tachiyomi.data.translation.ManyuPageMaterials
import eu.kanade.tachiyomi.data.translation.ManyuReaderQueue
import eu.kanade.tachiyomi.data.translation.ManyuRenderIndex
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import eu.kanade.tachiyomi.data.translation.isCompleteJpeg
import eu.kanade.tachiyomi.data.translation.moveAtomicallyTo
import eu.kanade.tachiyomi.data.translation.stageWrite
import eu.kanade.tachiyomi.data.translation.hex
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.TranslatorConfig
import okhttp3.OkHttpClient
import org.json.JSONObject
import tachiyomi.domain.chapter.model.Chapter
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal object TranslationRuntimeCheck {
    fun run(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        val details = StringBuilder()
        val result = Bundle()
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "manyu-n2-").toFile()
        var passed = false
        try {
            val app = ManyuTranslation(context)
            details.appendLine("configuredKey=${app.hasKey()} localModelsReady=${app.modelsReady()} custom=${app.configuration().custom}")
            checkCache(root, details)
            runBlocking {
                checkReaderSession(context, root, details)
                checkHttp(details)
                checkPriority(details)
            }
            passed = true
        } catch (e: Throwable) {
            details.appendLine(e.stackTraceToString())
        } finally {
            root.deleteRecursively()
        }
        result.putString("stream", "\n$details${if (passed) "PASS" else "FAIL"}\n")
        instrumentation.finish(if (passed) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }

    private suspend fun checkReaderSession(context: Context, root: File, details: StringBuilder) =
        withContext(Dispatchers.Main.immediate) {
            val storage = File(root, "reader")
            val pages = File(storage, "pages").apply { mkdirs() }
            val index = ManyuRenderIndex(pages, File(storage, "pages-v2.tsv"))
            val prefName = "manyu-n2-${root.name}"
            val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
            check(prefs.edit().putBoolean("reader_enabled", true).commit())
            val translation = ManyuTranslation(context, storage, prefs, index)
            val config = translation.configuration()
            val backend = "${config.custom}:${config.endpoint}:${config.model}:ja"
            val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
            val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
            try {
                val chapterPages = (101L..102L).map { id ->
                    val chapter = ReaderChapter(Chapter.create().copy(id = id, mangaId = 57, url = "local/$id"))
                    val page = ReaderPage(0).apply { this.chapter = chapter }
                    chapter.state = ReaderChapter.State.Loaded(listOf(page))
                    val value = "57:$id:local/$id:null:0:$backend:chs-context-v3"
                    val key = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).hex()
                    val image = File(pages, "$key-${ManyuTranslation.RENDER_REVISION}.jpg")
                    val staged = image.stageWrite { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                    staged.moveAtomicallyTo(image)
                    index.record(key, image, index.generation())
                    page to image
                }
                val session = translation.ReaderSession(scope, { _, _ -> emptyList() }, { _, _ -> })
                val (first, firstImage) = chapterPages[0]
                val (second, secondImage) = chapterPages[1]
                session.prime(first.chapter, "ja")
                check(first.translatedImage.value == firstImage)
                session.prime(second.chapter, "ja")
                check(first.translatedImage.value == null)
                check(second.translatedImage.value == secondImage)
                session.toggle()
                check(!session.enabled.value && second.translatedImage.value == null)
                details.appendLine("ReaderSession prime, same page number across chapters and toggle cleanup PASS")
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
                bitmap.recycle()
                context.deleteSharedPreferences(prefName)
            }
        }

    private fun checkCache(root: File, details: StringBuilder) {
        val pages = File(root, "pages")
        val index = File(root, "pages-v2.tsv")
        val cache = ManyuRenderIndex(pages, index)
        val key = "a".repeat(64)
        val basename = "b".repeat(64)
        val image = File(pages, "$basename-test.jpg")
        val bitmap = Bitmap.createBitmap(12, 16, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xffdddddd.toInt())
            val staged = image.stageWrite { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            check(cache.lookup(key, "test") == null)
            check(!image.isCompleteJpeg())
            staged.moveAtomicallyTo(image)
            cache.record(key, image, cache.generation())
            check(cache.lookup(key, "old") == null)
            check(ManyuRenderIndex(pages, index).lookup(key, "test") == image)
            index.writeText("incomplete file\n")
            val restarted = ManyuRenderIndex(pages, index)
            check(restarted.lookup(key, "test") == null)
            check(image.isCompleteJpeg())
            restarted.record(key, image, restarted.generation())
            check(ManyuRenderIndex(pages, index).lookup(key, "test") == image)

            val materials = ManyuPageMaterials(pages, basename)
            val line = TextLine(listOf(Pt(1f, 1f), Pt(8f, 1f), Pt(8f, 8f), Pt(1f, 8f)), 1f)
                .apply { text = "こんにちは" }
            val region = TextRegion(listOf(line), "h", 0f, 4f, 4f, 7f, 7f)
                .apply { translatedText = "你好" }
            val analysis = PageAnalysis(bitmap, listOf(region))
            check(!materials.write(analysis) { false })
            check(materials.read(12, 16) == null)
            check(materials.write(analysis) { write -> write(); true })
            check(materials.context() == listOf("こんにちは" to "你好"))
            check(materials.read(11, 16) == null)
            checkNotNull(materials.read(12, 16)).mask.recycle()
            val metadata = File(pages, "$basename.json")
            val json = JSONObject(metadata.readText())
            val mask = File(pages, "$basename.${json.getString("maskSha256")}.mask.png")
            mask.copyTo(File(pages, "$basename.mask.png"))
            mask.writeText("interrupted/corrupted mask")
            check(materials.read(12, 16) == null)
            metadata.writeText(json.getJSONArray("regions").toString())
            checkNotNull(materials.read(12, 16)).mask.recycle()
            val oldGeneration = restarted.generation()
            check(restarted.clear())
            check(!restarted.commitIfCurrent(oldGeneration) { error("Stale writer should not publish") })
            check(ManyuRenderIndex(pages, index).lookup(key, "test") == null)
            details.appendLine("cache atomic staging, checksum, legacy material, index restart and clear-generation PASS")
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun checkHttp(details: StringBuilder) = coroutineScope {
        MockEndpoint().use { server ->
            val translator = server.translator()
            server.add { reply(429, "{}", retryAfter = "1") }
            server.add { reply(503, "{}") }
            server.add { success() }
            val time = SystemClock.elapsedRealtime()
            val success = translator.translateDetailed(listOf("こんにちは"))
            val retryElapsed = SystemClock.elapsedRealtime() - time
            check(success.translations == listOf("你好") && success.error == null)
            check(success.usage?.promptTokens == 7 && success.usage?.completionTokens == 2)
            check(server.calls.get() == 3 && retryElapsed >= 1000L)
            details.appendLine("local HTTP 429 Retry-After + 503 -> 200 calls=3 elapsedMs=$retryElapsed tokens=7/2 (mock)")

            server.add { reply(402, "{}") }
            check(translator.translateDetailed(listOf("こんにちは")).statusCode == 402)
            check(server.calls.get() == 4)
            server.add { reply(200, body("<|2|>越界")) }
            check(translator.translateDetailed(listOf("こんにちは")).error != null)
            check(server.calls.get() == 5)

            val shortClient = OkHttpClient.Builder()
                .readTimeout(200, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
            repeat(2) {
                server.add {
                    headers(200, 10_000)
                    Thread.sleep(350)
                }
            }
            server.add { success() }
            val timed = server.translator(shortClient).translateDetailed(listOf("こんにちは"))
            check(timed.translations == listOf("你好"))
            check(server.calls.get() == 8)
            details.appendLine("local HTTP two body timeouts -> recovery PASS")
        }
        val offlinePort = ServerSocket(0).use { it.localPort }
        val endpoint = "http://127.0.0.1:$offlinePort/chat"
        val translator = LlmTranslator("mock", TranslatorConfig(apiBase = endpoint))
        check(translator.translateDetailed(listOf("こんにちは")).error == "ConnectException")
        MockEndpoint(offlinePort).use { recovered ->
            recovered.add { success() }
            check(translator.translateDetailed(listOf("こんにちは")).translations == listOf("你好"))
            check(recovered.calls.get() == 1)
        }
        details.appendLine("local HTTP unavailable endpoint -> restore -> same configuration recovery PASS")
    }

    private suspend fun checkPriority(details: StringBuilder) = coroutineScope {
        val queueTimes = mutableListOf<Long>()
        val cancelTimes = mutableListOf<Long>()
        MockEndpoint().use { server ->
            val translator = server.translator()
            repeat(12) {
                val headersSent = CompletableDeferred<Unit>()
                val disconnected = CompletableDeferred<Boolean>()
                val frontDone = CompletableDeferred<Boolean>()
                server.add {
                    headers(200, 10_000)
                    headersSent.complete(Unit)
                    socket.soTimeout = 3000
                    disconnected.complete(input.read() == -1)
                }
                server.add { success() }
                val visible = MutableStateFlow<String?>("chapter-a/0")
                val queue = ManyuReaderQueue<String, String>(
                    key = { it },
                    foreground = { page, _ ->
                        if (page == "chapter-b/0") {
                            queueTimes += SystemClock.elapsedRealtime() - requestedAt.get()
                            val translated = translator.translateDetailed(listOf("こんにちは"))
                            frontDone.complete(translated.translations == listOf("你好"))
                        }
                        true
                    },
                    prefetch = { page, setPage ->
                        if (page == "chapter-a/0") {
                            setPage("chapter-a/1")
                            translator.translateDetailed(listOf("遅い"))
                        }
                    },
                    stopping = { job ->
                        val start = SystemClock.elapsedRealtime()
                        job.invokeOnCompletion { cancelTimes += SystemClock.elapsedRealtime() - start }
                    },
                )
                val job = launch { queue.run(visible) }
                try {
                    withTimeout(5000L) {
                        headersSent.await()
                        requestedAt.set(SystemClock.elapsedRealtime())
                        visible.value = "chapter-b/0"
                        check(frontDone.await())
                        check(disconnected.await())
                    }
                } finally {
                    job.cancelAndJoin()
                }
            }
            check(server.calls.get() == 24 && queueTimes.size == 12 && cancelTimes.size == 12)
        }
        details.appendLine("local HTTP reader foreground/prefetch n=12 queueMs=$queueTimes p95=${p95(queueTimes)}")
        details.appendLine("local HTTP reader foreground/prefetch n=12 cancelMs=$cancelTimes p95=${p95(cancelTimes)}")
    }

    private val requestedAt = java.util.concurrent.atomic.AtomicLong()
    private fun p95(values: List<Long>) = values.sorted()[kotlin.math.ceil(values.size * 0.95).toInt() - 1]

    private fun body(translation: String) = JSONObject()
        .put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", translation))))
        .put("usage", JSONObject().put("prompt_tokens", 7).put("completion_tokens", 2)).toString()

    private class MockEndpoint(port: Int = 0) : Closeable {
        private val server = ServerSocket(port, 10, InetAddress.getByName("127.0.0.1"))
        private val actions = LinkedBlockingQueue<Exchange.() -> Unit>()
        val calls = AtomicInteger()
        private val worker = thread(name = "manyu-mock-http", isDaemon = true) {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: java.net.SocketException) { break }
                thread(name = "manyu-mock-request", isDaemon = true) {
                    client.use { socket ->
                        val exchange = Exchange(socket)
                        exchange.receive()
                        calls.incrementAndGet()
                        actions.poll()?.invoke(exchange) ?: error("Unexpected test request")
                    }
                }
            }
        }

        fun translator(client: OkHttpClient? = null): LlmTranslator {
            val cfg = TranslatorConfig(apiBase = "http://127.0.0.1:${server.localPort}/chat")
            return if (client == null) LlmTranslator("mock", cfg) else LlmTranslator("mock", cfg, client = client)
        }
        fun add(action: Exchange.() -> Unit) = check(actions.offer(action))
        override fun close() {
            server.close()
            worker.join(1000L)
        }
    }

    private class Exchange(val socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        private val output = socket.getOutputStream()

        fun receive() {
            var size = 0
            while (true) {
                val line = readLine()
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) size = line.substringAfter(':').trim().toInt()
            }
            repeat(size) { check(input.read() != -1) }
        }

        private fun readLine(): String = buildString {
            while (true) {
                val value = input.read()
                check(value != -1)
                if (value == '\n'.code) break
                if (value != '\r'.code) append(value.toChar())
            }
        }

        fun headers(status: Int, size: Int, retryAfter: String? = null) {
            val extra = retryAfter?.let { "Retry-After: $it\r\n" }.orEmpty()
            output.write(("HTTP/1.1 $status Mock\r\nContent-Type: application/json\r\n" +
                "Content-Length: $size\r\nConnection: close\r\n$extra\r\n").toByteArray())
            output.flush()
        }

        fun reply(status: Int, body: String, retryAfter: String? = null) {
            val bytes = body.toByteArray()
            headers(status, bytes.size, retryAfter)
            output.write(bytes)
            output.flush()
        }

        fun success() = reply(200, body("<|1|>你好"))
    }
}
