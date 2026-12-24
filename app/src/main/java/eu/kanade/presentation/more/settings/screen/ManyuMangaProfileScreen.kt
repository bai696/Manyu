package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.translation.MangaTermScanner
import eu.kanade.tachiyomi.data.translation.MangaTranslationProfile
import eu.kanade.tachiyomi.data.translation.MangaTranslationProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.material3.Switch
import eu.kanade.tachiyomi.data.translation.VisionNames
import eu.kanade.tachiyomi.data.translation.ChapterMemory
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay

/**
 * 按作品编辑翻译设定：固定译名 + 作品背景 + 本地专名扫描。
 *
 * 扫描只提供「原文 + 出现次数」，不生成中文译名——用户填的名字才是准的。
 */
class ManyuMangaProfileScreen(
    private val mangaId: Long,
    private val mangaTitle: String = "",
) : Screen() {

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val store = remember(context) { MangaTranslationProfiles(context) }
        val cacheDir = remember(context) { File(context.noBackupFilesDir, "manyu-translation/pages") }
        val memory = remember(mangaId) { VisionNames(context, mangaId) }
        val batch = remember(mangaId) { ChapterMemory(context, mangaId) }
        var useBatch by remember { mutableStateOf(batch.enabled) }
        var useNames by remember { mutableStateOf(memory.enabled) }
        var names by remember { mutableStateOf(runCatching { memory.read() }.getOrDefault(emptyList())) }
        var loaded by remember { mutableStateOf(false) }
        var termsText by remember { mutableStateOf("") }
        var characterNotes by remember { mutableStateOf("") }
        var background by remember { mutableStateOf("") }
        var message by remember { mutableStateOf("") }
        var scanning by remember { mutableStateOf(false) }
        var scanned by remember { mutableStateOf(false) }
        val candidates = remember { mutableStateListOf<MangaTermScanner.Candidate>() }
        val drafts = remember { mutableStateMapOf<String, String>() }

        if (!loaded) {
            val profile = store.load(mangaId)
            termsText = profile.terms.joinToString("\n") { it.first + "=" + it.second }
            background = profile.background
            characterNotes = profile.characterNotes
            loaded = true
        }

        fun parseTerms(): List<Pair<String, String>> = termsText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val src = line.substring(0, idx).trim()
                val dst = line.substring(idx + 1).trim()
                if (src.isEmpty() || dst.isEmpty()) null else src to dst
            }
            .toList()

        fun saveProfile() {
            val profile = MangaTranslationProfile(parseTerms(), background.trim(), characterNotes.trim())
            message = if (store.save(mangaId, profile)) "已保存。重开漫画可查看旧页译名修正。" else "保存失败"
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (mangaTitle.isBlank()) "本作译名与设定" else mangaTitle) },
                    navigationIcon = {
                        TextButton(onClick = { navigator.pop() }) { Text("返回") }
                    },
                )
            },
        ) { insets ->
            Column(
                Modifier.padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("只对这一部作品生效。留空＝不改行为。", style = MaterialTheme.typography.bodyMedium)

                OutlinedTextField(
                    value = termsText,
                    onValueChange = { termsText = it },
                    label = { Text("固定译名（每行一条：原文=中文）") },
                    placeholder = { Text("イヴ=伊芙") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 4,
                )
                Text(
                    "左边照抄原文，右边是你要的中文。手填译名优先。GPT 开启记忆时会随图片发送固定译名、作品背景和最近 80 条可用译名，并参考已译前页片段和已有剧情摘要。",
                    style = MaterialTheme.typography.bodySmall,
                )

                OutlinedTextField(
                    value = background,
                    onValueChange = { if (it.length <= 400) background = it },
                    label = { Text("作品背景（限 400 字）") },
                    placeholder = { Text("例：主角是转生者，说话偏现代；魔王军与人类交战三百年。") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                )
                Text(
                    "只写模型猜不到的东西：人物关系、称呼习惯、世界观专名。已用 " +
                        background.length + "/400 字",
                    style = MaterialTheme.typography.bodySmall,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(onClick = { saveProfile() }) { Text("保存") }
                    TextButton(onClick = { navigator.pop() }) { Text("关闭") }
                }
                if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodyMedium)

                HorizontalDivider()
                Text("作品自动记忆 · 记忆版 7（电脑 GPT / 直连 API 通用）", style = MaterialTheme.typography.titleMedium)
                Text("开启后新请求会提取人物、地点和组织。首次提取即试用。相同原名和类型出现不同译法时沿用首译，类型冲突时暂停。手动指定优先。仅修改固定译名后，重开旧页时会校正缓存中能明确匹配的名字。模型会结合画面和多处对白提取身份、性别、关系、称呼和别名。人物信息需两图一致且至少一次有直接陈述，纯推断留待核对。关闭后保留记录。")
                Switch(checked = useNames, onCheckedChange = {
                    memory.enabled = it
                    if (it && batch.enabled) batch.resume()
                    useNames = it
                })
                if (useNames) {
                    Text("后台集中记忆", style = MaterialTheme.typography.titleMedium)
                    Text("每 10 页或译到末页、切换章节时，额外提交本章已翻译的原文和译文做剧情摘要与跨页人物补录（纯文本请求，会额外消耗对应接口额度）。含重新打开的缓存页。关闭后暂停新批次。")
                    Switch(checked = useBatch, onCheckedChange = {
                        batch.enabled = it
                        useBatch = it
                        if (it) batch.resume()
                    })
                    if (useBatch) {
                        var status by remember { mutableStateOf(batch.status) }
                        var summary by remember { mutableStateOf(batch.summary) }
                        var blocked by remember { mutableStateOf(batch.blocked) }
                        LaunchedEffect(batch) {
                            while (true) {
                                val refresh = status != batch.status || summary != batch.summary
                                status = batch.status
                                summary = batch.summary
                                blocked = batch.blocked
                                if (refresh) {
                                    withContext(Dispatchers.IO) { runCatching { memory.read() }.getOrNull() }?.let { names = it }
                                }
                                delay(2500)
                            }
                        }
                        Text(status)
                        if (summary.isNotEmpty()) Text(summary)
                        TextButton(onClick = { batch.resume() }) { Text("检查并继续") }
                        if (blocked) {
                            var confirmSkip by remember { mutableStateOf(false) }
                            TextButton(onClick = {
                                if (confirmSkip) batch.skipUnknown()
                                confirmSkip = !confirmSkip
                            }) { Text(if (confirmSkip) "确认跳过 · 本批将不再提交" else "跳过未取回的批次") }
                        }
                    }
                    OutlinedTextField(
                        value = characterNotes,
                        onValueChange = { if (it.length <= 1200) characterNotes = it },
                        label = { Text("人物备注 · 身份、性别、别名和称呼") },
                        placeholder = { Text("例：고수 是女巫，称高秀女士。당근 是猫的名字。") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                    )
                    Text("仅填写已核实的信息。随本作 GPT 请求发送，已用 ${characterNotes.length}/1200 字。")
                    var removed by remember { mutableStateOf(memory.removedNames()) }
                    for (src in removed) {
                        TextButton(onClick = {
                            memory.allowAgain(src)
                            removed = memory.removedNames()
                        }) { Text("恢复自动收录 · $src") }
                    }
                    val fixed = parseTerms().toMap()
                    val recent = remember(names) { names.asReversed() }
                    var explore by remember { mutableStateOf(false) }
                    TextButton(onClick = { explore = !explore }) {
                        Text(if (explore) "收起档案" else "人物档案、关系网与剧情摘要（含剧透）")
                    }
                    if (explore) {
                        val people = recent.filter { it.kind == "人物" }
                        val labels = people.associate { it.src to (fixed[it.src] ?: it.zh) } + fixed
                        var person by remember { mutableStateOf("") }
                        OutlinedTextField(value = person, onValueChange = { person = it },
                            label = { Text("按人物查询双向关系") }, modifier = Modifier.fillMaxWidth())
                        val connections = people.flatMap { name ->
                            name.facts.filter { it.state == "确认" && it.target.isNotEmpty() }.map { name.src to it }
                        }
                        for (name in people.filter { it.src.contains(person) || labels[it.src].orEmpty().contains(person) }.take(20)) {
                            val label = labels[name.src] ?: name.zh
                            Text("$label · ${name.src}", style = MaterialTheme.typography.titleMedium)
                            val facts = name.facts.filter { it.state == "确认" && it.target.isEmpty() }
                            if (facts.isNotEmpty()) Text(facts.joinToString(" · ") { it.value })
                            for ((subject, fact) in connections.filter { it.first == name.src || it.second.target == name.src }) {
                                val who = labels[subject] ?: subject
                                val other = labels[fact.target] ?: fact.target
                                Text(when (fact.field) {
                                    "关系" -> "$who 是 $other 的${fact.value}"
                                    "称呼" -> "$who 称 $other 为「${fact.value}」"
                                    else -> "$who 的${fact.field}是 $other"
                                })
                            }
                        }
                        Text("剧情摘要 · 仅含已集中分析的片段", style = MaterialTheme.typography.titleMedium)
                        val plot = remember(names, explore) { runCatching { memory.summaries() }.getOrDefault(emptyList()) }
                        if (plot.isEmpty()) Text("开启后台集中记忆并完成新一批整理后显示。")
                        var limitPlots by remember { mutableStateOf(10) }
                        for (entry in plot.takeLast(limitPlots).asReversed()) Text(entry)
                        if (plot.size > limitPlots) TextButton(onClick = { limitPlots += 20 }) { Text("查看更早剧情") }
                    }
                    val review = recent.filter { (it.src !in fixed && it.state == "冲突") || it.address == "称谓不一致" || it.role == "待核对" || it.facts.any { fact -> fact.state == "冲突" || (fact.inferred && fact.state == "候选") } }
                    Text("共 ${names.size} 条 · 需核对 ${review.size} 条。手动指定优先，编辑后点保存。")
                    var query by remember { mutableStateOf("") }
                    var limit by remember { mutableStateOf(20) }
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it; limit = 20 },
                        label = { Text("搜索原名、译名、别名或关系") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val matches = (review + recent.filterNot { it in review }).filter {
                        it.src.contains(query) || it.zh.contains(query) || it.alternative.contains(query) ||
                            fixed[it.src]?.contains(query) == true || it.facts.any { fact ->
                                fact.state != "忽略" && (fact.value.contains(query) || fact.target.contains(query))
                            }
                    }
                    for (name in matches.take(limit)) {
                        HorizontalDivider()
                        Text("${name.kind} · ${name.src} → ${name.zh} · " +
                            (fixed[name.src]?.let { "指定为 $it" } ?: when {
                                name.state == "冲突" && name.usable -> "冲突 · 暂用首译"
                                name.state == "候选" -> "候选 · 试用中"
                                else -> name.state
                            }))
                        if (name.evidence.isNotBlank()) Text(name.evidence, style = MaterialTheme.typography.bodySmall)
                        if (name.alternative.isNotBlank()) {
                            Text("另一译法 · ${name.otherKind} · ${name.alternative}")
                            if (name.otherEvidence.isNotBlank()) Text(name.otherEvidence, style = MaterialTheme.typography.bodySmall)
                        }
                        for (fact in name.facts) {
                            Text("${fact.label} · ${fact.state}", style = MaterialTheme.typography.titleSmall)
                            Text(fact.evidence, style = MaterialTheme.typography.bodySmall)
                            if (fact.corroboration.isNotBlank()) {
                                Text("另一页 · ${fact.corroboration}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (fact.other.isNotBlank()) {
                                Text("另一记录 · ${fact.other}")
                                Text(fact.otherEvidence, style = MaterialTheme.typography.bodySmall)
                            }
                            Row {
                                TextButton(onClick = {
                                    val updated = (characterNotes.trim() + "\n" + name.src + " " + fact.label).trim()
                                    if (updated.length <= 1200) {
                                        characterNotes = updated
                                        message = "已填入人物备注，请核对并保存"
                                    } else message = "人物备注已满"
                                }) { Text("填入备注") }
                                TextButton(onClick = {
                                    runCatching {
                                        memory.toggleIgnored(name.src, fact)
                                        names = memory.read()
                                    }.onFailure { message = "忽略失败" }
                                }) { Text(if (fact.state == "忽略") "恢复核对" else "忽略此项") }
                            }
                        }
                        if (name.role.isNotBlank()) Text("原文称呼线索 · ${name.role}")
                        if (name.address == "称谓不一致") {
                            Text("译文称谓有冲突，可在人物备注中指定称呼。")
                            if (name.alternative.isBlank() && name.otherEvidence.isNotBlank()) Text(name.otherEvidence)
                        }
                        if (name.src !in fixed) {
                            fun useTranslation(value: String) {
                                termsText = (termsText.trim() + "\n" + name.src + "=" + value).trim()
                                message = "已填入固定译名，保存后生效"
                            }
                            val similar = remember(name, names, termsText) {
                                (fixed.keys + recent.filter { it.kind == name.kind && it.state != "冲突" }.map { it.src })
                                    .filter(name::resembles).take(3)
                            }
                            for (key in similar) {
                                val value = fixed[key] ?: recent.first { it.src == key }.zh
                                Text("拼写相近 · $key → $value")
                                TextButton(onClick = { useTranslation(value) }) { Text("给 ${name.src} 使用 $value") }
                            }
                            for (value in listOf(name.zh, name.alternative).filter { it.isNotBlank() }.distinct()) {
                                TextButton(onClick = { useTranslation(value) }) { Text("采用「$value」") }
                            }
                        }
                        TextButton(onClick = {
                            runCatching {
                                memory.forget(name.src)
                                removed = memory.removedNames()
                                names = memory.read()
                            }.onFailure { message = "移除失败" }
                        }) { Text("移除并停止自动收录此名") }
                    }
                    if (matches.size > limit) TextButton(onClick = { limit += 20 }) { Text("查看更多") }
                    FilledTonalButton(onClick = { saveProfile() }) { Text("保存作品设定") }
                    if (message.isNotEmpty()) Text(message)
                }
                HorizontalDivider()
                Text("专名扫描（本机，不联网）", style = MaterialTheme.typography.titleSmall)
                Text(
                    "从已译页面里提取片假名候选，不猜中文。出现次数只用于排序。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        enabled = !scanning,
                        onClick = {
                            scanning = true
                            scope.launch {
                                val existing = parseTerms().map { it.first }.toSet()
                                val found = withContext(Dispatchers.IO) {
                                    MangaTermScanner(cacheDir).scan(mangaId, existing)
                                }
                                candidates.clear()
                                candidates.addAll(found)
                                drafts.clear()
                                scanned = true
                                scanning = false
                                if (found.isEmpty()) message = "没有可扫描的页面：先翻译几页再来。"
                            }
                        },
                    ) { Text(if (scanning) "扫描中…" else "扫描已译页面") }
                }

                if (scanned && candidates.isEmpty()) {
                    Text("没有候选。可能是还没翻译过这部作品，或页面是旧版本缓存的。", style = MaterialTheme.typography.bodySmall)
                }

                candidates.forEach { candidate ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(candidate.term, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "出现 " + candidate.count + " 次｜" + candidate.sample,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        OutlinedTextField(
                            value = drafts[candidate.term].orEmpty(),
                            onValueChange = { drafts[candidate.term] = it },
                            label = { Text("译名") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            val dst = drafts[candidate.term].orEmpty().trim()
                            if (dst.isEmpty()) {
                                message = "先填译名再添加"
                            } else {
                                val merged = parseTerms() + (candidate.term to dst)
                                if (store.save(mangaId, MangaTranslationProfile(merged, background.trim(), characterNotes.trim()))) {
                                    termsText = merged.joinToString("\n") { it.first + "=" + it.second }
                                    candidates.remove(candidate)
                                    message = "已加入：" + candidate.term + " = " + dst
                                } else {
                                    message = "保存失败"
                                }
                            }
                        }) { Text("加入") }
                    }
                }
            }
        }
    }
}
