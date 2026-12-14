package li.joye.yakuyomi.engine

/**
 * 固定译名表：反复出现的专有名词、称呼、敬语，不让模型每次自己决定。
 *
 * 两层用法：
 * 1. [promptBlock] 把对照写进 system prompt，模型有据可依；
 * 2. [normalize] 在译文落地前做确定性替换，堵住「瓦尼亚 / 瓦托喵」这类音译漂移。
 *
 * 加了新角色就往 [terms] 里加一行；错的写法往 [variants] 里加。
 */
object TermGlossary {

    /** 原文 → 固定中文。长词放前面，避免「イヴ様」被「イヴ」先吃掉。 */
    val terms: List<Pair<String, String>> = listOf(
        "イヴ様" to "伊芙大人",
        "イヴ" to "伊芙",
        "ワニャ" to "瓦喵",
        "バカ姉貴" to "笨蛋老姐",
    )

    /** 模型可能吐出的错误写法 → 正字。只收同音异写，不做语义猜测。 */
    private val variants: Map<String, String> = mapOf(
        "瓦尼亚" to "瓦喵",
        "瓦尼雅" to "瓦喵",
        "瓦尼娅" to "瓦喵",
        "瓦托喵" to "瓦喵",
        "哇尼亚" to "瓦喵",
        "哇尼雅" to "瓦喵",
        "伊娃" to "伊芙",
        "夏娃" to "伊芙",
        "蠢姐姐" to "笨蛋老姐",
    )

    /** 追加到 system prompt 的对照段；空表时回传空字串。 */
    fun promptBlock(): String {
        if (terms.isEmpty()) return ""
        val pairs = terms.joinToString("；") { (src, dst) -> "「$src」→「$dst」" }
        return "- 固定译名，必须照用，不得音译成别的写法：$pairs。"
    }

    /** 译文落地前的确定性兜底。 */
    fun normalize(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        for ((wrong, right) in variants) {
            if (out.contains(wrong)) out = out.replace(wrong, right)
        }
        return out
    }
}
