package eu.kanade.tachiyomi.data.translation

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class VisionName @JvmOverloads constructor(
    val src: String,
    val zh: String,
    val kind: String,
    val first: String,
    val state: String = "候选",
    val alternative: String = "",
    val otherKind: String = "",
    val address: String = "",
    val evidence: String = "",
    val otherEvidence: String = "",
    val role: String = "",
    val facts: List<CharacterFact> = emptyList(),
) {
    // A different entity type may be a homonym. Never merge those automatically.
    val usable: Boolean get() = state in setOf("候选", "确认") ||
        (state == "冲突" && otherKind == kind && alternative.isNotEmpty())

    fun withFact(fact: CharacterFact): VisionName {
        val previous = facts.firstOrNull { it.sameSlot(fact) }
        if (previous == null) return if (facts.size < 16) copy(facts = facts + fact) else this
        return copy(facts = facts.map { if (it == previous) it.observe(fact) else it })
    }

    fun observe(next: VisionName): VisionName {
        if (state == "手动观察") return next
        val current = copy(evidence = evidence.ifBlank { next.evidence })
        return when {
            state == "冲突" && alternative.isNotEmpty() -> current
            zh != next.zh || kind != next.kind -> current.copy(
                state = "冲突", alternative = next.zh, otherKind = next.kind, otherEvidence = next.evidence,
            )
            state == "冲突" || first == next.first -> current
            else -> current.copy(state = "确认")
        }
    }

    // Observe explicit forms of address without counting them as new name confirmations.
    fun inspect(source: String, translation: String): VisionName {
        if (kind != "人物" || src !in source || zh !in translation) return this
        val suffix = translation.substringAfter(zh).trimStart()
        val title = when {
            suffix.startsWith("先生") -> "男称"
            listOf("女士", "夫人", "小姐").any { suffix.startsWith(it) } -> "女称"
            else -> ""
        }
        val newAddress = merge(address, title, "称谓不一致")
        val original = source.substringAfter(src).trimStart()
        val explicitRole = roles.entries.firstOrNull { (word, chinese) ->
            original.startsWith(word) && suffix.startsWith(chinese)
        }?.value.orEmpty()
        val newRole = merge(role, explicitRole, "待核对")
        val example = if (address.isNotBlank() && title.isNotBlank() && address != title && otherEvidence.isBlank()) {
            translation.take(80)
        } else otherEvidence
        return copy(address = newAddress, role = newRole, otherEvidence = example)
    }

    private fun merge(old: String, new: String, conflict: String): String = when {
        old.isEmpty() -> new
        new.isEmpty() || old == new -> old
        else -> conflict
    }

    private companion object {
        val roles = mapOf(
            "스승님" to "师父", "선생님" to "老师", "先生" to "老师", "교수" to "教授",
            "교수님" to "教授", "教授" to "教授", "공주" to "公主", "姫" to "公主",
            "왕자" to "王子", "王子" to "王子", "장군" to "将军", "将軍" to "将军",
        )
    }

    // 近形词只提示人工核对。两个音节的韩文需只有一个字母不同。
    fun resembles(other: String): Boolean {
        if (src == other || src.length != other.length || src.length < 2) return false
        if (src.length == 2 && !(src + other).all { it in '가'..'힣' }) return false
        fun normalized(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        val left = normalized(src)
        val right = normalized(other)
        return left.length == right.length && left.indices.count { left[it] != right[it] } == 1
    }
}

internal class VisionNames(context: Context, private val id: Long) {
    private val file = File(context.noBackupFilesDir, "manyu-translation/profiles/$id.vision.json")
    private val settings = context.getSharedPreferences("manyu_translation", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = id > 0 && settings.getBoolean("vision_names_$id", false)
        set(value) = settings.edit().putBoolean("vision_names_$id", value).apply()

    fun read(): List<VisionName> = synchronized(lock) {
        if (!file.exists()) return emptyList()
        val rows = JSONArray(file.readText())
        List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            VisionName(row.getString("src"), row.getString("zh"), row.getString("kind"),
                row.getString("first"), row.getString("state"), row.optString("alternative"),
                row.optString("otherKind"), row.optString("address"), row.optString("evidence"),
                row.optString("otherEvidence"), row.optString("role"), decodeFacts(row.optJSONArray("facts")))
        }
    }

    private fun decodeFacts(rows: JSONArray?): List<CharacterFact> {
        if (rows == null) return emptyList()
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            CharacterFact(
                row.getString("field"), row.getString("value"), row.optString("target"),
                row.getString("first"), row.getString("evidence"), row.getString("state"),
                row.optString("other"), row.optString("otherEvidence"),
                row.optBoolean("inferred"), row.optString("corroboration"),
            )
        }
    }

    private fun encodeFacts(facts: List<CharacterFact>): JSONArray {
        val rows = JSONArray()
        for (fact in facts) {
            rows.put(JSONObject().put("field", fact.field).put("value", fact.value).put("target", fact.target)
                .put("first", fact.first).put("evidence", fact.evidence).put("state", fact.state)
                .put("other", fact.other).put("otherEvidence", fact.otherEvidence)
                .put("inferred", fact.inferred).put("corroboration", fact.corroboration))
        }
        return rows
    }

    private fun save(names: Collection<VisionName>) {
        val rows = JSONArray()
        for (name in names) {
            rows.put(JSONObject().put("src", name.src).put("zh", name.zh).put("kind", name.kind)
                .put("first", name.first).put("state", name.state)
                .put("alternative", name.alternative).put("otherKind", name.otherKind)
                .put("address", name.address).put("evidence", name.evidence)
                .put("otherEvidence", name.otherEvidence).put("role", name.role).put("facts", encodeFacts(name.facts)))
        }
        file.writeAtomically { it.write(rows.toString().toByteArray()) }
    }

    fun removedNames(): Set<String> = settings.getStringSet("removed_$id", emptySet()).orEmpty()

    fun allowAgain(src: String) = synchronized(lock) {
        settings.edit().putStringSet("removed_$id", removedNames() - src).commit()
    }

    fun forget(src: String) = synchronized(lock) {
        val removed = settings.getStringSet("removed_$id", emptySet()).orEmpty()
        settings.edit().putStringSet("removed_$id", removed + src).commit()
        save(read().filterNot { it.src == src }.map { name ->
            name.copy(facts = name.facts.filterNot { it.target == src })
        })
    }

    fun toggleIgnored(src: String, selected: CharacterFact) = synchronized(lock) {
        save(read().map { name ->
            if (name.src != src) name else name.copy(facts = name.facts.map {
                when {
                    it != selected -> it
                    it.state == "忽略" -> it.copy(state = if (it.other.isEmpty()) "候选" else "冲突")
                    else -> it.copy(state = "忽略")
                }
            })
        })
    }

    private val archive = File(file.parentFile, "$id.scenes.json")

    private fun scenes(): List<JSONObject> {
        if (!archive.isFile) return emptyList()
        val rows = JSONArray(archive.readText())
        return List(rows.length()) { rows.getJSONObject(it) }
    }

    private fun storeScene(row: JSONObject) {
        val key = row.getString("key")
        val entries = scenes().filterNot { it.getString("key") == key } + row
        val out = JSONArray()
        val summaries = entries.filter { it.optBoolean("summary") }.takeLast(500)
        val recent = entries.filterNot { it.optBoolean("summary") }.takeLast(40)
        for (item in summaries + recent) out.put(item)
        archive.writeAtomically { it.write(out.toString().toByteArray()) }
    }

    fun rememberScene(chapter: Long, index: Int, groups: JSONArray, number: Float = -1f) = synchronized(lock) {
        if (enabled && groups.length() > 0) {
            val tail = (maxOf(0,groups.length()-3) until groups.length()).joinToString(" / ") {
                groups.getJSONObject(it).getString("zh").take(90)
            }
            storeScene(JSONObject().put("key","$chapter:$index").put("chapter",chapter).put("index",index)
                .put("number",number.toString()).put("text",tail))
        }
    }

    fun summaries(): List<String> = synchronized(lock) {
        scenes().filter { it.optBoolean("summary") }.sortedWith(compareBy(
            { it.optString("number").toFloatOrNull() ?: -1f }, { it.optInt("index") }
        )).map { it.getString("label") + "  " + it.getString("text") }
    }

    fun prompt(profile: MangaTranslationProfile, chapter: Long = -1L, index: Int = -1, number: Float = -1f): JSONObject {
        val fixed = profile.terms.toMap()
        require(fixed.size <= 120 && fixed.all { it.key.length <= 64 && it.value.length <= 64 }) {
            "GPT 最多支持 120 条固定译名，每项原文及译文各限 64 字"
        }
        val recent = read().asReversed()
        val learned = recent.filter { it.usable && it.src !in fixed }
            .take(80).associate { it.src to it.zh }
        val roles = recent.filter { (it.src in learned || it.src in fixed) && it.role.isNotEmpty() && it.role != "待核对" }
            .associate { it.src to it.role }
        val uncertain = recent.filter { it.address == "称谓不一致" && (it.src in fixed || it.src in learned) }
            .take(40).map { it.src }
        val available = learned.keys + fixed.keys
        val facts = JSONArray()
        for (name in recent) {
            if (name.src !in available || name.kind != "人物") continue
            for (fact in name.facts.sortedByDescending { it.field in setOf("称呼", "关系", "别名", "本名") }) {
                if (fact.state != "确认" || facts.length() >= 40) continue
                if (fact.target.isNotEmpty() && fact.target !in available) continue
                facts.put(JSONObject().put("subject", name.src).put("field", fact.field)
                    .put("value", fact.value).put("target", fact.target))
            }
        }
        val characters = recent.filter { it.kind == "人物" && it.src in available }.take(100).map { it.src }
        val history = synchronized(lock) { scenes() }
        val previous = history.filter { !it.optBoolean("summary") && it.optLong("chapter")==chapter &&
            it.optInt("index") in (index - 4) until index }.sortedBy { it.optInt("index") }.takeLast(2)
        val story = history.filter {
            val n = it.optString("number").toFloatOrNull() ?: -1f
            it.optBoolean("summary") && (if (it.optLong("chapter")==chapter) it.optInt("index") < index else n >= 0 && n < number)
        }.sortedWith(compareBy({ it.optString("number").toFloatOrNull() ?: -1f }, { it.optInt("index") })).takeLast(3)
        return JSONObject().put("visualFacts", true)
            .put("previous", JSONArray(previous.map { "第${it.optInt("index")+1}页 " + it.getString("text") }))
            .put("story", JSONArray(story.map { it.getString("text") })).put("characters", JSONArray(characters))
            .put("characterFacts", facts).put("fixed", JSONObject(fixed)).put("learned", JSONObject(learned))
            .put("background", profile.background.take(400))
            .put("characterNotes", profile.characterNotes.take(1200))
            .put("uncertainTitles", JSONArray(uncertain))
            .put("observedRoles", JSONObject(roles))
    }

    // Apply the latest choices to a display copy. Keep raw evidence for batch review.
    fun displayGroups(reply: JSONObject, profile: MangaTranslationProfile): JSONArray {
        val groups = reply.getJSONArray("groups")
        val rows = reply.optJSONArray("names") ?: return groups
        val pairs = buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                add(PageName(row.optString("src"), row.optString("zh"), row.optString("kind")))
            }
        }
        val resolver = NameResolver(read(), profile.terms.toMap(), pairs)
        val output = JSONArray()
        for (i in 0 until groups.length()) {
            val row = groups.getJSONObject(i)
            val zh = row.getString("zh")
            val corrected = resolver.correct(row.getString("src"), zh)
            output.put(if (corrected == zh) row else JSONObject(row.toString()).put("zh", corrected))
        }
        return output
    }

    // Flag a missing known name for review. Ordinary words and nicknames can coincide,
    // so a missing mention never licenses a blind substitution.
    fun missingMention(groups: JSONArray, profile: MangaTranslationProfile): Boolean {
        val expected = read().filter { it.kind == "人物" && it.usable && it.state != "候选" }
            .associate { it.src to it.zh } + profile.terms.toMap()
        for (i in 0 until groups.length()) {
            val g = groups.getJSONObject(i)
            val source = g.getString("src")
            val translated = g.getString("zh")
            if (expected.any { (src, zh) -> src.length >= 2 && src in source && zh !in translated }) return true
        }
        return false
    }

    fun record(reply: JSONObject, fixed: Map<String, String>): Unit = synchronized(lock) {
        if (!enabled || reply.optBoolean("partial")) return
        val rows = reply.optJSONArray("names") ?: return
        val names = read().filterNot { it.state == "手动观察" && it.src !in fixed }.associateByTo(linkedMapOf()) { it.src }
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val src = row.getString("src")
            if (src in fixed || src in removedNames()) continue
            val next = VisionName(
                src, row.getString("zh"), row.getString("kind"), reply.getString("hash"),
                evidence = row.optString("evidence").take(100),
            )
            val previous = names.remove(src)
            if (previous != null || names.size < 500) names[src] = previous?.observe(next) ?: next
        }
        val people = names.values.filter { it.kind == "人物" && it.usable }
            .associate { it.src to it.zh } + fixed
        val groups = reply.getJSONArray("groups")
        val observedPeople = people.toMutableMap()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val src = row.optString("src")
            if (src in people && row.optString("kind") == "人物") observedPeople[src] = row.getString("zh")
        }
        var changed = rows.length() > 0
        val hash = reply.getString("hash")
        fun rememberFact(subject: String, detail: CharacterFact) {
            val translated = people[subject] ?: return
            if (detail.target.isNotBlank() && (detail.target !in people || detail.target == subject)) return
            if (subject !in names && names.size >= 500) return
            val previous = names[subject] ?: VisionName(subject, translated, "人物", hash, "手动观察")
            if (previous.kind != "人物" || (!previous.usable && subject !in fixed)) return
            names[subject] = previous.withFact(detail)
            changed = true
        }

        for (i in 0 until groups.length()) {
            val group = groups.getJSONObject(i)
            val source = group.getString("src")
            val translation = group.getString("zh")
            CharacterFacts.extract(source, translation, observedPeople, hash)?.let { (subject, fact) ->
                rememberFact(subject, fact)
            }
            for ((src, zh) in fixed) {
                if ((src !in names || (names[src]?.state == "手动观察" && names[src]?.zh != zh)) && src in source && (zh + "先生" in translation ||
                        zh + "女士" in translation || zh + "小姐" in translation || zh + "夫人" in translation) &&
                    names.size < 500
                ) {
                    names[src] = VisionName(src, zh, "人物", reply.getString("hash"), "手动观察",
                        evidence = translation.take(80), facts = names[src]?.facts.orEmpty())
                }
            }
            for (entry in names.entries) {
                val old = entry.value
                if (old.src in fixed && fixed[old.src] != old.zh) continue
                val updated = old.inspect(source, translation)
                if (updated != old) {
                    entry.setValue(updated)
                    changed = true
                }
            }
        }
        val observations = reply.optJSONArray("observations") ?: JSONArray()
        for (index in 0 until minOf(observations.length(), 12)) {
            val item = observations.optJSONObject(index) ?: continue
            val subject = item.optString("subject")
            val target = item.optString("target")
            val field = item.optString("field")
            val value = item.optString("value")
            val inferred = item.optBoolean("inferred", true)
            if (field !in setOf("身份", "性别", "关系", "称呼", "别名", "本名")) continue
            if ((field in setOf("关系", "称呼", "别名", "本名")) != target.isNotEmpty()) continue
            if (value.isBlank() || value.length > 40 || (field == "性别" && (inferred || value !in listOf("男", "女")))) continue
            if (field in listOf("别名", "本名") && value != target) continue
            val group = groups.optJSONObject(item.optInt("group", -1)) ?: continue
            val source = group.getString("src")
            val quote = item.optString("quote")
            if (quote.isBlank() || quote !in source) continue
            val reason = item.optString("cue").take(50)
            val label = if (inferred) "画面推断" else "对白线索"
            val evidence = "$label · $quote → ${group.getString("zh").take(70)}\n$reason"
            rememberFact(subject, CharacterFact(field, value, target, hash, evidence, inferred = inferred))
        }
        if (changed) save(names.values)
    }

    fun mergeBatch(batch: MemoryBatch, result: JSONObject, fixed: Map<String, String>): String = synchronized(lock) {
        val names = read().associateByTo(linkedMapOf()) { it.src }
        val removed = settings.getStringSet("removed_$id", emptySet()).orEmpty()
        val entries = result.getJSONArray("entries")
        var terms = 0
        var facts = 0
        for (i in 0 until minOf(100, entries.length())) {
            val item = entries.optJSONObject(i) ?: continue
            val page = batch.pages.getOrNull(item.optInt("page", -1)) ?: continue
            val line = page.lines.getOrNull(item.optInt("line", -1)) ?: continue
            val src = item.optString("subject")
            if (src.isBlank() || src !in line.src || src in removed) continue
            val evidence = "第 ${page.index + 1} 页 · ${line.src.take(80)} → ${line.zh.take(80)}"
            val value = item.optString("value")
            if (value.isBlank() || value.length > 48) continue
            val previous = names[src]
            if (previous == null && names.size >= 500) continue
            val field = item.optString("field")
            if (field == "译名") {
                val kind = when (val declared = item.optString("kind")) {
                    "已有" -> previous?.kind ?: continue
                    else -> declared
                }
                if (src in fixed || value !in line.zh || kind !in listOf("人物", "地点", "组织", "技能")) continue
                val next = VisionName(src, value, kind, page.hash, evidence = evidence)
                names[src] = previous?.observe(next) ?: next
                terms++
                continue
            }
            if (field !in setOf("身份", "性别", "关系", "称呼", "本名", "别名", "来源", "特征", "职衔")) continue
            val target = item.optString("target")
            if (target == src || target in removed || (target.isNotEmpty() && target !in names && target !in fixed)) continue
            if (field in listOf("关系", "称呼", "本名", "别名") && target.isBlank()) continue
            val person = previous ?: fixed[src]?.let { VisionName(src, it, "人物", page.hash, "手动观察") } ?: continue
            if (person.kind != "人物" || (!person.usable && src !in fixed)) continue
            if (field == "性别" && (item.optBoolean("inferred", true) || value !in listOf("男", "女"))) continue
            if (field in listOf("本名", "别名") && value != target) continue
            val detail = CharacterFact(field, value, target, page.hash,
                evidence + "\n" + item.optString("reason").take(100), inferred = item.optBoolean("inferred", true))
            names[src] = person.withFact(detail)
            facts++
        }
        save(names.values)
        val summary = result.optString("summary").trim().take(120)
        if (summary.isNotEmpty() && batch.pages.isNotEmpty()) {
            val last = batch.pages.maxOf { it.index }
            val chapter = batch.pages.first().chapter
            val number = scenes().lastOrNull { it.optLong("chapter") == chapter }?.optString("number").orEmpty()
            val title = if ((number.toFloatOrNull() ?: -1f) >= 0) "第${number.removeSuffix(".0")}章" else "章节 $chapter"
            val covered = batch.pages.map { it.index + 1 }.sorted().joinToString("、")
            storeScene(JSONObject().put("key","summary:$chapter:$last").put("summary",true).put("chapter",chapter)
                .put("number",number).put("index",last).put("label","$title · 第${covered}页").put("text",summary))
        }
        "上批 ${batch.pages.size} 页 · 处理译名 $terms 条、人物线索 $facts 条 · ${result.optLong("usage")} Token"
    }

    companion object {
        private val lock = Any()

        /** 仅携带固定译名、作品背景与人物备注（未开启自动收录时也供直连模式使用）。 */
        fun profilePrompt(profile: MangaTranslationProfile): JSONObject {
            val fixed = profile.terms.toMap()
            require(fixed.size <= 120 && fixed.all { it.key.length <= 64 && it.value.length <= 64 }) {
                "GPT 最多支持 120 条固定译名，每项原文及译文各限 64 字"
            }
            return JSONObject()
                .put("glossaryOnly", true)
                .put("visualFacts", false)
                .put("fixed", JSONObject(fixed))
                .put("background", profile.background.take(400))
                .put("characterNotes", profile.characterNotes.take(1200))
        }
    }
}
