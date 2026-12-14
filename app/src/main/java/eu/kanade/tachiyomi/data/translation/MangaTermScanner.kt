package eu.kanade.tachiyomi.data.translation

import org.json.JSONObject
import java.io.File

/**
 * 本地专名候选扫描：只读已译页面的原文，不改译文、不联网、不产生 API 调用。
 *
 * 结论只作「候选 + 出现次数」，中文译名一律留给用户填——
 * 让模型猜译名正是「瓦托喵」这类错误的来源。
 */
internal class MangaTermScanner(private val cacheDir: File) {

    data class Candidate(val term: String, val count: Int, val sample: String)

    private val katakana = Regex("[ァ-ヴー]{2,12}")
    private val honorific = listOf("様", "さん", "ちゃん", "君", "先生")

    fun scan(mangaId: Long, exclude: Set<String>, limit: Int = 40): List<Candidate> {
        if (mangaId == 0L) return emptyList()
        val counts = HashMap<String, Int>()
        val samples = HashMap<String, String>()
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        for (file in files) {
            val page = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
            val identity = page.optJSONObject("identity") ?: continue
            if (identity.optLong("mangaId", 0L) != mangaId) continue
            for (arrayName in listOf("regions", "untranslated")) {
                val regions = page.optJSONArray(arrayName) ?: continue
                for (i in 0 until regions.length()) {
                    val text = regions.optJSONObject(i)?.optString("source").orEmpty()
                    if (text.isBlank()) continue
                    for (match in katakana.findAll(text)) {
                        val term = match.value.trim('ー')
                        if (term.length < 2) continue
                        if (term in exclude) continue
                        counts[term] = (counts[term] ?: 0) + 1
                        if (samples[term] == null) samples[term] = text.take(40)
                    }
                }
            }
        }
        return counts.entries
            .map { Candidate(it.key, it.value, samples[it.key].orEmpty()) }
            .sortedWith(compareByDescending<Candidate> { score(it) }.thenByDescending { it.count })
            .take(limit)
    }

    /** 频次只用于排序：短名、只出现一次的重要角色不该被机械过滤。 */
    private fun score(candidate: Candidate): Int {
        var value = candidate.count * 10
        if (honorific.any { candidate.sample.contains(candidate.term + it) }) value += 30
        if (candidate.term.endsWith("ッ")) value -= 8
        return value
    }
}
