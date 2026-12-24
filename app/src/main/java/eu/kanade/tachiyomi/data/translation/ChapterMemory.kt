package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File

internal class ChapterMemory(context: Context, private val mangaId: Long) {
    private val app = context.applicationContext
    private val file = File(app.noBackupFilesDir, "manyu-translation/batches/$mangaId.json")
    private val settings = app.getSharedPreferences("manyu_translation", Context.MODE_PRIVATE)
    private val names = VisionNames(app, mangaId)
    private val setting = "batch_enabled_$mangaId"
    private val progress = "batch_status_$mangaId"

    var enabled: Boolean
        get() = mangaId > 0 && settings.getBoolean(setting, false)
        set(value) {
            settings.edit().putBoolean(setting, value).apply()
        }

    val status: String get() = settings.getString(progress, null) ?: "等待本作 GPT 译页"
    private fun allowed() = enabled && names.enabled

    private fun read(): MemoryQueue {
        if (!file.exists() && !File(file.path + ".bak").exists()) return MemoryQueue()
        return Json.decodeFromString<MemoryQueue>(AtomicFile(file).readFully().decodeToString())
    }

    private fun save(queue: MemoryQueue) {
        file.writeAtomically { it.write(Json.encodeToString(MemoryQueue.serializer(), queue).toByteArray()) }
        val pending = queue.waiting.size + (queue.active?.pages?.size ?: 0)
        val message = "已分析 ${queue.analyzed} 页 · 待处理 $pending 页 · 跳过 ${queue.skipped} 页"
        settings.edit().putString(progress, message).putString("batch_summary_$mangaId", queue.lastSummary)
            .putBoolean("batch_blocked_$mangaId", queue.active?.blocked == true).apply()
    }

    val summary: String get() = settings.getString("batch_summary_$mangaId", "").orEmpty()
    val blocked: Boolean get() = settings.getBoolean("batch_blocked_$mangaId", false)
    private fun notice(text: String, blocked: Boolean = false) {
        settings.edit().putString(progress, text).putBoolean("batch_blocked_$mangaId", blocked).apply()
    }

    fun collect(chapter: Long, index: Int, last: Boolean, reply: JSONObject) {
        if (!allowed() || reply.optBoolean("partial")) return
        runCatching {
            val groups = reply.getJSONArray("groups")
            val lines = List(groups.length()) { i ->
                val group = groups.getJSONObject(i)
                MemoryLine(group.getString("src"), group.getString("zh"))
            }
            if (lines.isEmpty()) return
            synchronized(lock) {
                val queue = read()
                queue.add(MemoryPage(chapter, index, reply.getString("hash"), lines), last)
                save(queue)
            }
        }.onFailure { notice("记忆队列保存失败，请检查存储") }
    }

    fun closeChapter(chapter: Long) {
        if (!allowed()) return
        scope.launch {
            runCatching {
                synchronized(lock) {
                    val queue = read()
                    if (queue.waiting.any { it.chapter == chapter }) {
                        queue.closed.add(chapter)
                        save(queue)
                    }
                }
                resume()
            }.onFailure { notice("章末整理暂停，请检查存储") }
        }
    }

    fun skipUnknown() {
        scope.launch {
            runCatching {
                synchronized(lock) {
                    val queue = read()
                    val current = queue.active ?: return@synchronized
                    if (current.blocked) {
                        queue.finish(current.token, true, "未取回的批次已跳过")
                        save(queue)
                        settings.edit().putBoolean("batch_blocked_$mangaId", false).apply()
                    }
                }
                resume()
            }.onFailure { notice("跳过失败，请检查存储") }
        }
    }

    fun resume() {
        if (!allowed()) return
        synchronized(lock) {
            if (!running.add(mangaId)) {
                again.add(mangaId)
                return
            }
        }
        scope.launch {
            try {
                delay(1800)
                process()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (VisionPage.isDirectMode(app)) {
                    notice("直连后台整理暂未完成 · 点检查并继续可重试")
                } else {
                    notice("等待恢复 · 请重新测试配对，已发批次仅查询")
                }
            } finally {
                val restart = synchronized(lock) {
                    running.remove(mangaId)
                    again.remove(mangaId)
                }
                if (restart) resume()
            }
        }
    }

    private suspend fun process() {
        var polls = 0
        while (allowed()) {
            val batch = synchronized(lock) {
                val queue = read()
                val existing = queue.active
                val selected = queue.next()
                if (existing == null) save(queue)
                selected
            } ?: return
            val result = batch.result
            if (result != null) {
                synchronized(lock) {
                    val queue = read()
                    if (queue.active?.token != batch.token || !allowed()) return
                    val profile = MangaTranslationProfiles(app).load(mangaId)
                    val summary = names.mergeBatch(batch, JSONObject(result), profile.terms.toMap())
                    queue.finish(batch.token, false, summary)
                    save(queue)
                    settings.edit().putBoolean("batch_blocked_$mangaId", false).apply()
                }
                polls = 0
                continue
            }
            if (VisionPage.isDirectMode(app)) {
                val cfg = DirectVisionStore.loadConfig(app)
                if (!cfg.isReady) {
                    notice("待配置直连 API · 配置后自动继续整理")
                    return
                }
                notice("直连后台整理中 · ${batch.pages.size} 页")
                val directResult = try {
                    DirectVisionClient().analyzeMemoryBatch(cfg, batch)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DirectVisionException) {
                    val hint = if (e.rateLimited) {
                        "直连整理触发限流，稍后自动继续"
                    } else {
                        "直连整理未完成：${e.userMessage}"
                    }
                    notice(hint)
                    return
                }
                synchronized(lock) {
                    val queue = read()
                    val active = queue.active ?: return
                    if (active.token != batch.token) return
                    active.result = directResult
                    active.blocked = false
                    save(queue)
                }
                polls = 0
                continue
            }
            val connection = VisionPage.connection()
            if (connection == null) {
                notice("待连接 · 请测试配对以继续整理")
                return
            }
            val (host, secret) = connection
            val request = JSONObject().put("op", "memory-status").put("token", batch.token)
            if (!batch.submitted) {
                val ready = JSONObject(VisionLink.send(host, secret, "{}"))
                if (!ready.optBoolean("batchV5")) {
                    notice("请使用记忆版 5 电脑助手")
                    return
                }
                if (!allowed()) return
                request.put("op", "memory-submit")
                val payload = JSONObject(Json.encodeToString(MemoryBatch.serializer(), batch))
                request.put("pages", payload.getJSONArray("pages"))
                synchronized(lock) {
                    val queue = read()
                    if (queue.active?.token != batch.token || !allowed()) return
                    queue.active?.submitted = true
                    save(queue)
                }
            }
            val response = JSONObject(VisionLink.send(host, secret, request.toString()))
            require(response.getString("token") == batch.token)
            val state = response.getString("state")
            synchronized(lock) {
                val queue = read()
                val active = queue.active ?: return
                if (active.token != batch.token) return
                when (state) {
                    "ready" -> {
                        active.result = response.getJSONObject("result").toString()
                        active.blocked = false
                        save(queue)
                    }
                    "busy" -> {
                        if (!batch.submitted) active.submitted = false
                        save(queue)
                        notice("助手正忙，等待空闲")
                    }
                    "running" -> notice("后台整理中 · ${batch.pages.size} 页")
                    else -> {
                        active.blocked = true
                        save(queue)
                        notice("结果未取回 · 重新配对查询或跳过该批", true)
                        return
                    }
                }
            }
            if (state != "ready") {
                if (++polls >= 75) {
                    notice("等待助手 · 下次配对或翻译时继续")
                    return
                }
                delay(2500)
            }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lock = Any()
        val running = mutableSetOf<Long>()
        val again = mutableSetOf<Long>()
    }
}
