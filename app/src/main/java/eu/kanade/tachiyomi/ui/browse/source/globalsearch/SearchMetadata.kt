package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.ui.work.alternateWorkQuery
import eu.kanade.tachiyomi.ui.work.hasHanTitle
import eu.kanade.tachiyomi.ui.work.normalizedTitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** Title equivalence for retrieval only. Never use a metadata hit to link chapters. */
internal object SearchMetadata {
    private val local = listOf(
        // Do not expand broad synonyms such as 异人 or Weirdo into exact identities.
        listOf("一人之下", "The Outcast", "Yi Ren Zhi Xia", "Hitori no Shita: The Outcast", "一人之下 THE OUTCAST"),
        listOf("小辣椒与萝卜头", "Pepper&Carrot", "Pepper and Carrot", "小辣椒与萝卜头 (Pepper&Carrot)"),
        listOf("我独自升级", "Solo Leveling", "나 혼자만 레벨업", "俺だけレベルアップな件", "I Level Up Alone"),
        listOf("海贼王", "航海王", "One Piece", "ワンピース", "원피스"),
        listOf("蓝色监狱", "Blue Lock", "ブルーロック", "블루 록"),
        listOf("鬼灭之刃", "Demon Slayer", "Demon Slayer: Kimetsu no Yaiba", "鬼滅の刃", "귀멸의 칼날"),
        listOf("间谍过家家", "间谍家家酒", "Spy x Family", "SPY×FAMILY", "スパイファミリー", "스파이 패밀리"),
        listOf("全知读者视角", "全知读者的视角", "Omniscient Reader", "Omniscient Reader's Viewpoint", "전지적 독자 시점"),
        listOf("神之塔", "Tower of God", "신의 탑", "神之塔 -Tower of God-"),
        listOf("一拳超人", "一击男", "One-Punch Man", "ワンパンマン", "원펀맨"),
        listOf(
            "关于我转生后成为史莱姆的那件事", "关于我转生变成史莱姆这档事", "关于我转生成为史莱姆的那件事",
            "转生成史莱姆", "转生史莱姆", "转生成为史莱姆", "That Time I Got Reincarnated as a Slime",
            "転生したらスライムだった件", "전생했더니 슬라임이었던 건에 대하여",
        ),
        listOf("钢之炼金术师", "Fullmetal Alchemist", "鋼の錬金術師"),
        listOf("火影忍者", "Naruto", "ナルト", "나루토"),
        listOf("葬送的芙莉莲", "Frieren", "Frieren: Beyond Journey's End", "葬送のフリーレン", "장송의 프리렌"),
        listOf("咒术回战", "Jujutsu Kaisen", "呪術廻戦", "주술회전"),
        listOf("进击的巨人", "Attack on Titan", "進撃の巨人", "진격의 거인"),
        listOf("电锯人", "链锯人", "Chainsaw Man", "チェンソーマン", "체인소 맨"),
    ).flatMap { group -> group.map { normalizedTitle(it) to group } }.toMap()

    private data class Entry(val names: List<String>, val expires: Long)
    private val cache = LinkedHashMap<String, Entry>()
    private val mutex = Mutex()
    private var retryAfter = 0L
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(1800, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false).followRedirects(false).build()
    }

    /** Local-only Chinese aliases for Han queries: never hits AniList or injects foreign names. */
    fun resolveChineseOnly(query: String): List<String> {
        val key = normalizedTitle(query)
        return local[key].orEmpty().filter { it.hasHanTitle() }
    }

    suspend fun resolve(query: String, remote: Boolean): List<String> {
        val key = normalizedTitle(query)
        local[key]?.let { return it }
        if (key.length !in 2..90 || query.length > 128 || "://" in query || query.startsWith("src:")) {
            return emptyList()
        }
        return mutex.withLock {
            val now = System.nanoTime() / 1_000_000
            cache[key]?.takeIf { it.expires > now }?.let { return@withLock it.names }
            if (!remote || now < retryAfter) return@withLock emptyList()
            try {
                // A number of Chinese aliases in this catalogue exist only in traditional script.
                // Ask for both in one request, then require one distinct, exact media ID.
                val traditional = if (query.all { it in '一'..'鿿' || it.isWhitespace() }) {
                    alternateWorkQuery(query, "zh-hant")
                } else {
                    null
                }
                val fields = "type:MANGA,format_not_in:[NOVEL]){id title{native english romaji} synonyms}"
                val operation = if (traditional == null) {
                    "query(\$q:String!){Page(perPage:6){media(search:\$q,$fields}}"
                } else {
                    "query(\$q:String!,\$t:String!){Page(perPage:6){media(search:\$q,$fields}" +
                        " other:Page(perPage:6){media(search:\$t,$fields}}"
                }
                val body = buildJsonObject {
                    put("query", operation)
                    put("variables", buildJsonObject {
                        put("q", query)
                        if (traditional != null) put("t", traditional)
                    })
                }
                val request = Request.Builder().url("https://graphql.anilist.co")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                val names = client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        retryAfter = now + if (response.code == 429) 120_000 else 30_000
                        return@withLock emptyList()
                    }
                    parse(query, response.body.string())
                }
                cache[key] = Entry(names, now + if (names.isEmpty()) 300_000 else 86_400_000)
                if (cache.size > 128) cache.remove(cache.keys.first())
                names
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                retryAfter = now + 30_000
                emptyList()
            }
        }
    }

    fun parse(query: String, body: String): List<String> {
        val key = normalizedTitle(query)
        val data = Json.parseToJsonElement(body).jsonObject["data"]?.jsonObject ?: return emptyList()
        val media = listOf("Page", "other").flatMap { field ->
            data[field]?.jsonObject?.get("media")?.jsonArray.orEmpty()
        }
        return media.map { it.jsonObject }.filter { it["id"] != null }.distinctBy { it["id"] }.map { record ->
            val titles = record["title"]?.jsonObject
            val primary = listOf("native", "english", "romaji").mapNotNull { titles?.get(it)?.jsonPrimitive?.contentOrNull }
            val aliases = record["synonyms"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
            (primary + aliases).filter { it.length in 2..120 && it.none(Char::isISOControl) && "://" !in it }
                .distinct().take(32)
        }.singleOrNull { names -> names.any { normalizedTitle(it) == key } }.orEmpty()
    }
}

internal fun preferredQuery(query: String, language: String, names: List<String>): String {
    val lang = language.lowercase().substringBefore('-').substringBefore('_')
    val name = when (lang) {
        "ko" -> names.firstOrNull { it.any { ch -> ch in '가'..'힣' } }
        "ja" -> names.firstOrNull { it.any { ch -> ch in 'ぁ'..'ヿ' } }
        "all" -> if (query.hasHanTitle()) query else preferredQuery(query, "en", names)
        "en" -> names.firstOrNull { it.any { ch -> ch in 'A'..'Z' || ch in 'a'..'z' } && it.none { ch -> ch in '一'..'鿿' || ch in 'ぁ'..'ヿ' || ch in '가'..'힣' } }
        "zh" -> names.firstOrNull { it.hasHanTitle() }
        else -> null
    }
    val basis = name ?: query
    return alternateWorkQuery(basis, language) ?: basis
}

/** Secondary searches run only after the first pass misses, inside the existing shared budget. */
internal fun fallbackQuery(query: String, primary: String, language: String, names: List<String>): String {
    if (primary != query) return query
    if (query.hasHanTitle()) {
        // For Chinese queries, only fall back between Simplified and Traditional Chinese,
        // never to English or other foreign languages.
        return alternateWorkQuery(query, "zh-hant") ?: alternateWorkQuery(query, "zh") ?: query
    }
    return query
}
