package eu.kanade.tachiyomi.data.translation

import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal class AutoGpt(private val a: ReaderActivity) {
    private val prefs = a.getSharedPreferences("vision_autogpt", Context.MODE_PRIVATE)
    private val choices = listOf("关闭", "仅当前页", "提前 3 页", "提前 5 页", "提前 10 页",
        "本章剩余页", "本章及后 1 章", "本章及后 2 章", "本章及后 3 章")
    private val events = Channel<Unit>(Channel.CONFLATED)
    private var focus: ReaderPage? = null
    private var retry: Job? = null
    private var offline = false
    private var mode = 0
    private var resumed = false
    private var blocked: String? = null
    private val loading = mutableSetOf<Deferred<Boolean>>()
    private var width = 3
    private val running = MutableStateFlow(0)
    private val anchorRunning = MutableStateFlow(0)
    private val reviews = mutableSetOf<Pair<Long,Int>>()
    private val inflight = mutableSetOf<ReaderPage>()
    val progress = MutableStateFlow("")
    fun review(page: ReaderPage, needed: Boolean) {
        val key = page.chapter.chapter.id to page.index
        if (needed) reviews.add(key) else reviews.remove(key)
        updateProgress()
    }
    private fun updateProgress() {
        val here = focus ?: return
        val id = here.chapter.chapter.id
        val pages = here.chapter.pages.orEmpty()
        val completed = pages.count { it.visionLayer.value.plan != null }
        val active = inflight.joinToString("、") {
            (if (it.chapter.chapter.id != id) "后章 " else "") + (it.index + 1)
        }
        val unchecked = reviews.filter { it.first == id }.map { it.second + 1 }.sorted().take(5)
        progress.value = buildString {
            if (mode != 0) {
                append("本章已就绪 $completed/${pages.size}")
                if (active.isNotEmpty()) append(" · 处理中 $active")
                else append(" · 并发 ${minOf(width, VisionPage.effectiveCapacity())}")
            }
            if (unchecked.isNotEmpty()) append("  待核对页 " + unchecked.joinToString("、"))
        }
    }
    private val skipped = mutableSetOf<Pair<Long, Int>>()
    @Volatile private var generation = 0L
    val status = MutableStateFlow("自动关")

    init {
        a.lifecycleScope.launch {
            VisionPage.restore(a)
            if (VisionPage.activeTarget() != null) wake()
            for (event in events) {
                val anchor = focus ?: continue
                val version = generation
                if (!resumed || mode == 0 || blocked != null) continue
                if (offline) {
                    reconnect()
                    continue
                }
                val target = VisionPage.activeTarget() ?: continue
                delay(320)
                if (generation != version) continue
                launch worker@{
                    try {
                        runWindow(anchor, version, target, mode)
                        if (generation == version) status.value = "自动开"
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                    } catch (e: Exception) {
                        if (mode == 0 || target != VisionPage.activeTarget() || (version != generation && e.message?.contains("429") != true)) return@worker
                        generation++
                        if (target is VisionTarget.DirectApi && e is DirectVisionException && e.httpStatus in setOf(401, 403)) {
                            blocked = "API Key 无效或无权限"
                            status.value = "待配置"
                            if (resumed) toast("API 自动翻译已暂停 · $blocked")
                            return@worker
                        }
                        if (e is VisionPage.LinkLost && e.wasSafe) {
                            offline = true
                            reconnect()
                            return@worker
                        }
                        blocked = if (e is VisionPage.LinkLost) "旧助手未确认结果，请手动检查后继续" else e.message?.take(120) ?: "请检查连接"
                        status.value = "已暂停"
                        val prefix = when (target) {
                            is VisionTarget.DirectApi -> "API 自动翻译已暂停"
                            is VisionTarget.OfflineFree -> "离线自动翻译已暂停"
                            is VisionTarget.PcAssistant -> "GPT 自动翻译已暂停"
                        }
                        if (resumed) toast("$prefix · $blocked")
                    } finally { updateProgress() }
                }
            }
        }
    }

    private fun reconnect() {
        val target = VisionPage.activeTarget() ?: return
        if (target is VisionTarget.OfflineFree) {
            offline = false
            return
        }
        if (retry?.isActive == true || !resumed || mode == 0) return
        val direct = target is VisionTarget.DirectApi
        retry = a.lifecycleScope.launch {
            var seconds = 2
            while (offline && resumed && mode != 0 && target == VisionPage.activeTarget()) {
                status.value = if (direct) "网络离线" else "电脑离线"
                delay(seconds * 1000L)
                status.value = "重连中"
                try {
                    val safe = VisionPage.probeTarget(target)
                    ensureActive()
                    if (!offline || !resumed || mode == 0 || target != VisionPage.activeTarget()) return@launch
                    offline = false
                    if (!direct && !safe) {
                        blocked = "助手不支持安全续传，请手动继续"
                        status.value = "已暂停"
                    } else {
                        status.value = if (direct) "API 在线" else "电脑在线"
                        wake()
                    }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (direct && e is DirectVisionException && e.httpStatus in setOf(401, 403)) {
                        offline = false
                        blocked = "API Key 无效或无权限"
                        status.value = "待配置"
                        return@launch
                    }
                    if (!direct && (e is java.security.GeneralSecurityException || e.message == "HTTP 403")) {
                        offline = false
                        blocked = "请核对电脑配对码"
                        status.value = "待配对"
                        return@launch
                    }
                    seconds = minOf(30,seconds*2)
                }
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(a, text, Toast.LENGTH_LONG).show()
    private fun wake() {
        generation++
        if (!resumed || mode == 0 || !offline) {
            retry?.cancel()
            retry = null
        }
        loading.toList().forEach { it.cancel() }
        updateProgress()
        val direct = VisionPage.isDirectMode()
        status.value = when {
            mode == 0 -> "自动关"
            blocked != null -> "已暂停"
            VisionPage.activeTarget() == null -> if (direct) "待配置" else "待配对"
            offline -> if (direct) "网络离线" else "电脑离线"
            else -> "自动开"
        }
        events.trySend(Unit)
    }

    fun select(page: ReaderPage) {
        if (focus === page) return
        val id = page.chapter.chapter.mangaId
        if (focus?.chapter?.chapter?.mangaId != id) {
            mode = prefs.getInt("mode_$id", 0).takeIf { it in choices.indices } ?: 0
            blocked = null
            skipped.clear()
            width = prefs.getInt("width_$id", 3).coerceIn(1, 6)
            reviews.clear()
        }
        focus = page
        wake()
    }

    fun foreground(active: Boolean) {
        resumed = active
        wake()
    }

    fun disconnected() {
        offline = false
        blocked = null
        wake()
    }

    fun connected() {
        offline = false
        if (VisionPage.activeTarget() == null) return
        blocked = null
        wake()
    }

    fun configure() {
        val page = focus ?: return toast("请等待页面加载")
        val id = page.chapter.chapter.mangaId
        val direct = VisionPage.isDirectMode()
        var chosen = mode
        val speed = android.widget.SeekBar(a).apply { max = 5; progress = width - 1 }
        val label = android.widget.TextView(a)
        fun redraw() {
            label.text = if (direct) {
                "并发上限 ${speed.progress + 1} 页 · 受直连配置上限约束"
            } else {
                "并发上限 ${speed.progress + 1} 页 · 旧版助手仅支持 1 页"
            }
        }
        redraw()
        speed.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar, n: Int, user: Boolean) = redraw()
            override fun onStartTrackingTouch(bar: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(bar: android.widget.SeekBar) {}
        })
        val title = if (blocked != null) "已暂停 · $blocked" else if (direct) "本作视觉 API 自动翻译" else "本作 GPT 自动翻译"
        AlertDialog.Builder(a).setTitle(title)
            .setSingleChoiceItems(choices.toTypedArray(), chosen) { _, index -> chosen = index }
            .setView(android.widget.LinearLayout(a).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(label)
                addView(speed)
                addView(android.widget.TextView(a).apply {
                text = if (direct) {
                    "开启后，在阅读器前台自动发送未缓存的漫画页至所配视觉 API，消耗对应接口额度。整章模式可能发送大量图片。切出暂停，已提交页仍会完成。"
                } else {
                    "开启后，在阅读器前台自动发送未缓存的漫画页，消耗 ChatGPT 额度。整章模式可能发送大量图片。切出暂停，已提交页仍会完成。"
                }
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, pad)
                })
            })
            .setNegativeButton("取消", null)
            .setPositiveButton("应用") { _, _ ->
                if (focus?.chapter?.chapter?.mangaId != id) return@setPositiveButton
                offline = false
                mode = chosen
                width = speed.progress + 1
                prefs.edit().putInt("mode_$id", mode).putInt("width_$id", width).apply()
                blocked = null
                wake()
                if (mode != 0 && VisionPage.activeTarget() == null) VisionPage.show(a, page)
                else toast(choices[mode])
            }.show()
    }

    private suspend fun ready(page: ReaderPage): Boolean = coroutineScope {
        if (page.status == Page.State.Ready && page.stream != null) return@coroutineScope true
        val loader = page.chapter.pageLoader ?: return@coroutineScope false
        val job = async {
            withTimeoutOrNull(18000L) {
                coroutineScope {
                    val load = launch(Dispatchers.IO) { loader.loadForTranslation(page) }
                    try {
                        page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                        page.status == Page.State.Ready && page.stream != null
                    } finally { load.cancel() }
                }
            } ?: false
        }
        loading.add(job)
        try { job.await() } finally { loading.remove(job) }
    }

    private suspend fun runWindow(anchor: ReaderPage, version: Long, target: VisionTarget, choice: Int) {
        val window = GptWindow(choice)
        val chapter = anchor.chapter
        val limit = minOf(width, VisionPage.effectiveCapacity()).coerceIn(1, 6)
        val failure = java.util.concurrent.atomic.AtomicReference<Exception?>()
        fun current() = generation == version && VisionPage.activeTarget() == target && failure.get() == null
        suspend fun scan(book: ReaderChapter, start: Int) = coroutineScope {
            val pages = book.pages ?: return@coroutineScope
            var tail: Job? = null
            for (page in pages) {
                if (page.index < start) continue
                if (!current() || !window.takePage()) break
                val key = book.chapter.id to page.index
                if (key in skipped || page.visionLayer.value.plan != null || VisionPage.hidden(a, page)) continue
                val isAnchor = page === anchor
                running.first {
                    !current() || AutoGptSlotPolicy.canStart(
                        isAnchor = isAnchor,
                        running = it,
                        anchorRunning = anchorRunning.value,
                        limit = limit,
                    )
                }
                if (!current()) break
                if (page.visionLayer.value.plan != null || VisionPage.hidden(a, page)) continue
                val previous = tail
                running.value++
                if (isAnchor) anchorRunning.value++
                inflight.add(page)
                status.value = if (isAnchor) "翻译中" else "预译中"
                updateProgress()
                tail = launch(start = CoroutineStart.UNDISPATCHED) {
                    var phase = "加载原图"
                    try {
                        if (ready(page)) {
                            if (current()) VisionPage.process(a, page, target,
                                true, ::current, foreground = isAnchor,
                                beforeCommit = { previous?.join() }) { phase = it }
                        } else if (current() && isAnchor) {
                            failure.compareAndSet(null, IllegalStateException("页面未加载，请稍后继续"))
                        }
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                    } catch (e: VisionPage.LinkLost) {
                        failure.compareAndSet(null, e)
                    } catch (e: DirectVisionException) {
                        if (e.httpStatus in setOf(401, 403)) failure.compareAndSet(null, e)
                        else failure.compareAndSet(null, IllegalStateException(VisionPage.explain(e, phase)))
                    } catch (e: VisionPage.VisionFailure) {
                        if (e.message?.contains("本页没有识别到可译文字") == true) skipped.add(key)
                        else failure.compareAndSet(null, e)
                    } catch (e: Exception) {
                        failure.compareAndSet(null, IllegalStateException(VisionPage.explain(e, phase)))
                    } finally {
                        // Preserve ordering even for cache hits, empty pages and failed requests.
                        try { previous?.join() } finally {
                            if (isAnchor) anchorRunning.value = (anchorRunning.value - 1).coerceAtLeast(0)
                            running.value--
                            inflight.remove(page)
                            updateProgress()
                        }
                    }
                }
            }
            tail?.join()
            failure.get()?.let { throw it }
            Unit
        }
        scan(chapter, anchor.index)
        if (!current() || window.remaining == 0) return
        val following = a.viewModel.followingTranslationChapters(chapter, window.chapters)
        for (next in following) {
            if (!current() || window.remaining == 0) break
            a.viewModel.withTranslationChapter(next) { loaded -> scan(loaded, 0) }
        }
    }
}

internal object AutoGptSlotPolicy {
    /**
     * Reserve an express priority slot for the currently viewed reading page ([isAnchor])
     * so background prefetches draining from a previous page never block the active page.
     */
    fun canStart(
        isAnchor: Boolean,
        running: Int,
        anchorRunning: Int,
        limit: Int,
    ): Boolean {
        val safeLimit = limit.coerceAtLeast(1)
        return if (isAnchor) {
            running < safeLimit || (anchorRunning == 0 && running <= safeLimit)
        } else {
            running < safeLimit
        }
    }
}

internal class GptWindow(choice: Int) {
    var remaining = when (choice) {
        1 -> 1
        2 -> 4
        3 -> 6
        4 -> 11
        in 5..8 -> Int.MAX_VALUE
        else -> 0
    }
        private set
    val chapters = when (choice) {
        in 2..4 -> 1
        in 6..8 -> choice - 5
        else -> 0
    }
    fun takePage(): Boolean {
        if (remaining <= 0) return false
        remaining--
        return true
    }
}
