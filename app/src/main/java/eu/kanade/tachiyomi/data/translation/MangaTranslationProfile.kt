package eu.kanade.tachiyomi.data.translation

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 按作品保存的翻译偏好：用户自己维护的固定译名 + 作品背景。
 *
 * 存成单个 JSON（每部作品一个文件），不进数据库——改坏了删文件即可复原，
 * 也不需要 DB migration。空白 profile 的行为与旧版完全一致。
 */
data class MangaTranslationProfile(
    val terms: List<Pair<String, String>> = emptyList(),
    val background: String = "",
    val characterNotes: String = "",
) {
    val isBlank: Boolean get() = terms.isEmpty() && background.isBlank()

    val visionRevision: String
        get() = if (characterNotes.isEmpty()) revision else
            revision + "-" + java.security.MessageDigest.getInstance("SHA-256")
                .digest(characterNotes.toByteArray()).hex()

    /** 参与缓存键：改了译名或背景，旧译文必须作废。 */
    val revision: String
        get() {
            if (isBlank) return "p0"
            val raw = terms.joinToString("|") { it.first + "=" + it.second } + "#" + background
            return "p" + Integer.toHexString(raw.hashCode())
        }
}

internal class MangaTranslationProfiles(context: Context) {

    private val dir = File(context.noBackupFilesDir, "manyu-translation/profiles")

    private fun fileFor(mangaId: Long) = File(dir, "$mangaId.json")

    fun load(mangaId: Long): MangaTranslationProfile = runCatching {
        val file = fileFor(mangaId)
        if (!file.exists()) return MangaTranslationProfile()
        val json = JSONObject(file.readText())
        val array = json.optJSONArray("terms")
        val terms = buildList {
            for (i in 0 until (array?.length() ?: 0)) {
                val item = array!!.optJSONObject(i) ?: continue
                val src = item.optString("src").trim()
                val dst = item.optString("dst").trim()
                if (src.isNotEmpty() && dst.isNotEmpty()) add(src to dst)
            }
        }
        MangaTranslationProfile(terms, json.optString("background").trim(), json.optString("characterNotes"))
    }.getOrDefault(MangaTranslationProfile())

    // Prior term-only revisions can reuse raw OCR and translation, never cross background edits.
    fun compatible(mangaId: Long): List<String> = runCatching {
        val rows = JSONObject(fileFor(mangaId).readText()).optJSONArray("visionHistory") ?: return emptyList()
        List(minOf(rows.length(), 128)) { rows.optString(it) }
            .filter { it.matches(Regex("p[0-9a-f]{1,8}(-[0-9a-f]{64})?")) }
    }.getOrDefault(emptyList())

    fun save(mangaId: Long, profile: MangaTranslationProfile): Boolean = runCatching {
        val before = load(mangaId)
        val history = if (before.background == profile.background.trim() && before.characterNotes == profile.characterNotes) {
            (listOf(before.visionRevision) + compatible(mangaId)).distinct().filterNot { it == profile.visionRevision }.take(128)
        } else emptyList()
        if (profile.isBlank && profile.characterNotes.isBlank() && history.isEmpty()) {
            val file = fileFor(mangaId)
            return !file.exists() || file.delete()
        }
        dir.mkdirs()
        val json = JSONObject()
        json.put("visionHistory", JSONArray(history))
        json.put("background", profile.background.trim())
        json.put("characterNotes", profile.characterNotes)
        val array = JSONArray()
        profile.terms.forEach { (src, dst) ->
            array.put(JSONObject().put("src", src).put("dst", dst))
        }
        json.put("terms", array)
        fileFor(mangaId).writeAtomically { it.write(json.toString().toByteArray()) }
        true
    }.getOrDefault(false)
}
