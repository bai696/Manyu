package li.joye.yakuyomi.engine

/**
 * 按页命中词条：只把这一页真正出现的译名注入提示词，词表再长也不撑爆 prompt。
 *
 * 规则（朴素但够用）：
 * 1. 长词优先——先让「イヴ様」占住文字区间，再让「イヴ」去找剩下的位置；
 * 2. 区间独占——被长词覆盖的字符不再参与短词匹配，但短词独立出现时照常命中；
 * 3. 不做词性/分詞——日文没有空格，上分詞器的代价（体积+延迟）大于收益，
 *    误配率靠「长词优先 + 后面再按实际情况调」控制，而不是靠词典。
 */
object TermMatcher {

    /** 后面紧跟片假名 ⇒ 只是更长词的前缀（イヴァン 里的 イヴ），不算命中。 */
    private fun boundaryOk(text: String, start: Int, length: Int): Boolean {
        val next = text.getOrNull(start + length) ?: return true
        return next !in 'ァ'..'ヴ'
    }

    /** 返回本页命中的词条（保持词表顺序无意义，按长词在前返回）。 */
    fun match(text: String, terms: List<Pair<String, String>>): List<Pair<String, String>> {
        if (text.isEmpty() || terms.isEmpty()) return emptyList()
        val valid = terms.filter { it.first.isNotBlank() && it.second.isNotBlank() }
        if (valid.isEmpty()) return emptyList()
        val sorted = valid.sortedByDescending { it.first.length }
        val covered = BooleanArray(text.length)
        val hits = mutableListOf<Pair<String, String>>()
        for ((src, dst) in sorted) {
            var free = false
            var index = text.indexOf(src)
            while (index >= 0) {
                var clear = true
                for (i in index until index + src.length) {
                    if (covered[i]) {
                        clear = false
                        break
                    }
                }
                if (clear && boundaryOk(text, index, src.length)) {
                    free = true
                    for (i in index until index + src.length) covered[i] = true
                }
                index = text.indexOf(src, index + 1)
            }
            if (free) hits += src to dst
        }
        return hits
    }
}
