package eu.kanade.tachiyomi.data.translation

internal data class CharacterFact(
    val field: String,
    val value: String,
    val target: String,
    val first: String,
    val evidence: String,
    val state: String = "候选",
    val other: String = "",
    val otherEvidence: String = "",
    val inferred: Boolean = false,
    val corroboration: String = "",
) {
    val label: String
        get() = when (this.field) {
            "关系" -> "是 $target 的$value"
            "称呼" -> "称 $target 为「$value」"
            else -> "${this.field} · $value"
        }

    fun sameSlot(next: CharacterFact) = field == next.field && (field !in listOf("关系", "称呼", "别名") || target == next.target)

    fun observe(next: CharacterFact): CharacterFact = when {
        state == "冲突" || state == "忽略" -> this
        // A direct statement can supersede a tentative visual guess, never a verified fact.
        value != next.value && inferred && !next.inferred && state == "候选" ->
            next.copy(corroboration = "早期推断待复核 · " + evidence.take(100))
        value != next.value -> copy(state = "冲突", other = next.value, otherEvidence = next.evidence)
        state == "确认" -> this
        first == next.first -> if (inferred && !next.inferred) next else this
        inferred && next.inferred -> copy(corroboration = next.evidence)
        else -> copy(state = "确认", inferred = false, corroboration = next.evidence)
    }
}

internal object CharacterFacts {
    private val identities = mapOf(
        "여자" to "女", "여성" to "女", "女性" to "女", "女の子" to "女", "소녀" to "女",
        "남자" to "男", "남성" to "男", "男性" to "男", "男の子" to "男", "소년" to "男",
        "마녀" to "女巫", "魔女" to "魔女", "기사" to "骑士", "騎士" to "骑士",
        "선생님" to "老师", "教師" to "老师", "공주" to "公主", "王女" to "公主",
        "왕자" to "王子", "王子" to "王子", "마법사" to "魔法师", "魔法使い" to "魔法师",
        "고양이" to "猫", "猫" to "猫", "강아지" to "狗", "犬" to "狗",
    )
    private val relations = mapOf(
        "스승" to "师父", "스승님" to "师父", "師匠" to "师父", "제자" to "弟子", "弟子" to "弟子",
        "아버지" to "父亲", "父親" to "父亲", "어머니" to "母亲", "母親" to "母亲",
        "누나" to "姐姐", "언니" to "姐姐", "姉" to "姐姐", "오빠" to "哥哥", "형" to "哥哥",
        "兄" to "哥哥", "여동생" to "妹妹", "남동생" to "弟弟", "妹" to "妹妹", "弟" to "弟弟",
        "선배" to "前辈", "先輩" to "前辈", "후배" to "后辈", "後輩" to "后辈", "친구" to "朋友", "友達" to "朋友", "딸" to "女儿", "娘" to "女儿",
        "아들" to "儿子", "息子" to "儿子",
    )
    private val endings = listOf("입니다", "이에요", "예요", "이다", "이야", "야", "です", "だ")
    private val punctuation = Regex("[。.!！]+$")
    private val spaces = Regex("\\s+")

    private fun clean(text: String) = text.replace(spaces, "").replace(punctuation, "")

    // Restrict both sides to a whole affirmative statement with the same subject.
    fun extract(
        source: String, translation: String, people: Map<String, String>, hash: String,
    ): Pair<String, CharacterFact>? {
        if (source.length > 100 || translation.length > 100) return null
        val raw = clean(source)
        val zh = clean(translation)
        // Explicit "A calls B ..." is directed speech, not evidence about kinship or sex.
        if (raw.endsWith("부른다") || raw.endsWith("呼ぶ")) {
            val titles = mapOf("언니" to "姐姐", "누나" to "姐姐", "오빠" to "哥哥", "형" to "哥哥",
                "선배" to "前辈", "선배님" to "前辈", "お姉ちゃん" to "姐姐", "お兄ちゃん" to "哥哥", "先輩" to "前辈")
            val named = people.filter { (src, name) -> src in raw && name in zh }
            for ((src, name) in named) for ((target, other) in named) {
                if (src == target || name == other) continue
                for ((word, title) in titles) {
                    if (zh != name + "叫" + other + title && zh != name + "称" + other + "为" + title) continue
                    val direct = if (raw.endsWith("呼ぶ")) raw == src + "は" + target + "を" + word + "と呼ぶ"
                    else listOf("은", "는").any { topic ->
                        listOf("을", "를").any { obj ->
                            listOf("라고", "이라고").any { raw == src + topic + target + obj + word + it + "부른다" }
                        }
                    }
                    if (direct) return src to CharacterFact("称呼", title, target, hash, "$source → $translation")
                }
            }
            return null
        }
        val ending = endings.firstOrNull { raw.endsWith(it) } ?: return null
        val stem = raw.removeSuffix(ending)
        val present = people.filter { (src, name) -> src in stem && name in zh }
        for ((src, name) in present) {
            fun fact(field: String, value: String, target: String = "") =
                src to CharacterFact(field, value, target, hash, "$source → $translation")
            val predicate = listOf("은", "는", "이", "가", "は", "が")
                .firstOrNull { stem.startsWith(src + it) }
            if (predicate != null && zh.startsWith(name + "是")) {
                val tail = stem.removePrefix(src + predicate)
                val chinese = zh.removePrefix(name + "是").removePrefix("一名").removePrefix("一个")
                val identity = identities[tail]
                if (identity != null) {
                    val gender = identity == "男" || identity == "女"
                    if (chinese == identity || (gender && chinese in listOf("${identity}性", "${identity}人", "${identity}孩", "${identity}的"))) {
                        return fact(if (gender) "性别" else "身份", identity)
                    }
                }
                for ((other, translated) in present) {
                    if (other == src || translated == name) continue
                    val prefix = listOf(other + "의", other + "の").firstOrNull { tail.startsWith(it) } ?: continue
                    val role = relations[tail.removePrefix(prefix)] ?: continue
                    if (chinese == translated + "的" + role) return fact("关系", role, other)
                }
            }
            for ((alias, translated) in present) {
                if (alias == src || translated == name) continue
                if (listOf("의별명은", "의본명은", "の別名は", "の愛称は", "の本名は").none { stem == src + it + alias }) continue
                val field = if (stem == src + "의본명은" + alias || stem == src + "の本名は" + alias) "本名" else "别名"
                val labels = if (field == "本名") listOf("本名", "真名") else listOf("别名", "昵称", "绰号", "外号")
                if (labels.any { zh == name + "的" + it + "是" + translated }) return fact(field, alias, alias)
            }
        }
        return null
    }
}
