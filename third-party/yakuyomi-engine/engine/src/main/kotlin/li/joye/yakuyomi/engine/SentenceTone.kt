package li.joye.yakuyomi.engine

/**
 * 句尾语气修正。
 *
 * OCR 常把「！」读成「？」（竖排里两道短横最容易认错），而模型看到问号就当疑问句翻。
 * prompt 层只能"请求"模型别照抄标点，实测会失效，所以这里做确定性兜底：
 * **日文原文没有任何语法层面的疑问线索时，中文译文里的问号一律改成感叹号。**
 *
 * 关键：**不把 OCR 吐出来的「？」当成疑问证据**——那正是我们要怀疑的东西。
 * 只认语法线索（疑问词、か、ですか、「の？」这类助词+问号）。
 */
object SentenceTone {

    /** 真疑问的语法线索。出现任意一个就保持原样。 */
    private val QUESTION_MARKERS = listOf(
        "か？", "か?", "の？", "の?", "ですか",
        "どう", "なに", "何", "だれ", "誰", "どこ", "いつ", "なぜ",
        "なんで", "いくつ", "いくら", "どんな", "どれ",
    )

    private fun looksLikeQuestion(source: String): Boolean {
        val s = source.trim()
        val body = s.dropLastWhile { it == '？' || it == '?' || it == '！' || it == '!' || it.isWhitespace() }
        if (body.length < 5) return true // 「本当に？」「マジで？」这类无从判断，不动
        return QUESTION_MARKERS.any { it in s }
    }

    /** 原文不像疑问句：译文里所有问号改成感叹号（OCR 常把两个气泡并成一句，问号可能在中间）。 */
    fun fixQuestionMarks(source: String, target: String): String {
        if (target.isEmpty()) return target
        if (looksLikeQuestion(source)) return target
        return target.replace('？', '！').replace('?', '！')
    }
}
