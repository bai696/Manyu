package eu.kanade.tachiyomi.data.translation

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.VisionLayer
import kotlinx.coroutines.*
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

    @Volatile private var revision = 0L
    @Volatile private var loaded = false
    @Volatile private var persisted = false

    @Synchronized private fun restoreDisk(c: Context) {
        if (loaded) return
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

    private fun slot(page: ReaderPage) =
        "${page.chapter.chapter.mangaId}:${page.chapter.chapter.id}:${page.index}"

    private const val ORIGINAL = "original:"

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
                val filename = expected.removePrefix(ORIGINAL)
                if (filename.isBlank()) return@withContext null
                val mangaId = page.chapter.chapter.mangaId
                val memory = VisionNames(app, mangaId)
                val learning = memory.enabled
                val store = MangaTranslationProfiles(app)
                val profile = if (learning) store.load(mangaId) else MangaTranslationProfile()
                val prefixes = if (learning) {
                    (listOf(profile.visionRevision) + store.compatible(mangaId)).map { "names-v1-$mangaId-$it" }
                } else listOf("v1")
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
                    val plan = ManyuTranslation(app).vision(bmp, groups)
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
        page.visionLayer.value.original || selection(a).getString(slot(page), null)?.startsWith(ORIGINAL) == true

    suspend fun process(
        a: ReaderActivity, page: ReaderPage, target: String, secret: String,
        automatic: Boolean, allowed: () -> Boolean, foreground: Boolean = true,
        fresh: Boolean = false, beforeCommit: suspend () -> Unit = {}, phase: (String) -> Unit,
    ): Boolean = guarded(page) {
        val requestRevision = revision
        if (automatic && (!allowed() || hidden(a, page) || page.visionLayer.value.plan != null)) return@guarded false
        val mangaId = page.chapter.chapter.mangaId
        val memory = VisionNames(a, mangaId)
        val batch = ChapterMemory(a, mangaId)
        val chapterId = page.chapter.chapter.id
        val last = page.chapter.pages?.lastOrNull()?.index == page.index
        val (plan, cached, savedFile, review) = withContext(Dispatchers.IO) {
            val (encoded, w, h) = bitmapGate.withLock {
                val original = decode(page)
                try { Triple(encode(original), original.width, original.height) } finally { original.recycle() }
            }
            val (raw, id) = encoded
            run {
                val learning = memory.enabled
                val profile = if (learning) MangaTranslationProfiles(a).load(mangaId) else MangaTranslationProfile()
                val key = if (learning) "names-v1-$mangaId-${profile.visionRevision}" else "v1"
                val primary = durable(a,"vision-$key-$id.json")
                var file = local(a, primary.name)
                if (learning && !file.isFile) {
                    file = MangaTranslationProfiles(a).compatible(mangaId).asSequence()
                        .map { local(a, "vision-names-v1-$mangaId-$it-$id.json") }
                        .firstOrNull { it.isFile } ?: primary
                }
                var cached = !fresh && file.isFile
                if (cached) {
                    val hit = runCatching { JSONObject(file.readText()) }.getOrNull()
                    val cachedModel = hit?.optString("model").orEmpty()
                    if (hit == null || hit.optString("hash") != id || hit.optBoolean("partial") || (learning && hit.optInt("namesVersion") != 1) || (model.isNotEmpty() && cachedModel.isNotEmpty() && cachedModel != model)) {
                        file = primary
                        cached = false
                    }
                }
                val ticket = File(a.noBackupFilesDir, primary.name + ".request")
                phase(if (cached) "读取缓存" else "电脑通信")
                val reply = if (cached) JSONObject(file.readText()) else {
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
                val result = bitmapGate.withLock {
                    val image = decode(page)
                    try {
                        check(image.width == w && image.height == h)
                        ManyuTranslation(a).vision(image, groups)
                    } finally { image.recycle() }
                }
                check(result.cards.isNotEmpty())
                if (fresh && reply.optBoolean("partial")) error("重译结果不完整，保留原缓存")
                if (learning && reply.optInt("namesVersion") != 1) {
                    error("请使用自动译名版电脑助手")
                }
                if (!cached && !reply.optBoolean("partial")) {
                    if (learning) {
                        phase("保存译名")
                        memory.record(reply, profile.terms.toMap())
                    }
                    phase("保存缓存")
                    file = primary
                    file.writeAtomically { it.write(reply.toString().toByteArray()) }
                    ticket.delete()
                } else if (cached) keep(a, file)
                if (learning && !reply.optBoolean("partial")) {
                    memory.rememberScene(chapterId, page.index, groups, page.chapter.chapter.chapterNumber.toFloat())
                }
                if (!cached && !automatic) remember(a,requestRevision,target,secret,reply.optString("model").ifBlank { null },reply.optInt("parallel",capacity))
                if (learning && batch.enabled && !reply.optBoolean("partial")) {
                    // Summaries should inherit the same resolved names as the rendered page.
                    batch.collect(chapterId, page.index, last, JSONObject().put("hash", id).put("groups", groups))
                    batch.resume()
                }
                val review = reply.optBoolean("partial") || (reply.optJSONArray("review")?.length() ?: 0) > 0 ||
                    (learning && memory.missingMention(groups, profile))
                PageResult(result, cached, file.name.takeUnless { reply.optBoolean("partial") }, review)
            }
        } ?: return@guarded false
        if (automatic && hidden(a, page)) return@guarded cached
        if (savedFile != null) selection(a).edit().putString(slot(page), savedFile).apply()
        page.visionLayer.value = VisionLayer(plan)
        a.autoGpt.review(page, review)
        cached
    }

    private data class PageResult(val plan: li.joye.manyu.overlay.DrawPlan, val cached: Boolean,
        val file: String?, val review: Boolean)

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
        fun translate(target: String, secret: String, fresh: Boolean = false) {
            val waiting = AlertDialog.Builder(a).setTitle("电脑 GPT").setMessage("正在读取缓存或翻译本页…")
                .setCancelable(false).setNegativeButton("停止等待") { _,_ -> active?.cancel(); note("已提交的请求可能仍消耗额度") }.show()
            active = a.lifecycleScope.launch {
                var phase = "解码页面"
                try {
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
        val connection = paired
        if (quick && connection != null) {
            translate(connection.first, connection.second)
            return
        }
        val form = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(48,8,48,0) }
        val ip = EditText(a).apply { hint = "电脑 IPv4 地址"; setText(host); isSingleLine = true }
        val pin = EditText(a).apply {
            hint = "电脑显示的 20 位配对码"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(code)
            isSingleLine = true
        }
        if (memory.enabled) form.addView(android.widget.TextView(a).apply {
            text = "GPT 自动译名已开启 · 随图片发送本作固定译名、人物备注、背景及可用译名"
        })
        if (memory.enabled && batch.enabled) form.addView(android.widget.TextView(a).apply {
            text = "集中记忆 · " + batch.status
        })
        form.addView(ip); form.addView(pin)
        val ping = android.widget.Button(a).apply { text = "测试配对（不发图片）" }
        val info = android.widget.TextView(a)
        val clear = android.widget.Button(a).apply { text = "忘记配对" }
        val actions = LinearLayout(a)
        actions.addView(ping)
        actions.addView(clear)
        form.addView(actions)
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
        form.addView(info)
        val refresh = android.widget.CheckBox(a).apply { text = "重新翻译本页（跳过缓存，会消耗额度）" }
        form.addView(refresh)
        ping.setOnClickListener {
            val address = ip.text.toString().trim()
            val key = pin.text.toString().filterNot { it.isWhitespace() || it == '-' }.uppercase()
            ping.isEnabled = false
            val expected = revision
            info.text = "连接中…"
            a.lifecycleScope.launch {
                try {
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
        AlertDialog.Builder(a).setTitle("电脑 GPT · 第 ${page.number} 页")
            .setMessage("配对成功后在本机加密保存。优先读取本机缓存。未命中时将本页发送到配对电脑，由电脑提交给 OpenAI，使用 ChatGPT 套餐额度。仅连接信任的电脑。")
            .setView(form).setNegativeButton("取消",null)
            .setNeutralButton("显示原文") { _,_ ->
                showOriginal(a, page)
            }
            .setPositiveButton("翻译本页") { _,_ ->
                val host = ip.text.toString().trim()
                val code = pin.text.toString().filterNot { it.isWhitespace() || it == '-' }.uppercase()
                translate(host, code, refresh.isChecked)
            }.show()
    }
    class VisionFailure(msg: String) : Exception(msg)
}
