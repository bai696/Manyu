package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.work.ManyuWorkRow
import eu.kanade.tachiyomi.ui.work.hasHanTitle
import tachiyomi.domain.manga.model.Manga

@Composable
internal fun ManyuSearchResults(
    query: String,
    results: List<SearchWork>,
    onOpen: (Manga) -> Unit,
    chapterCounts: Map<String, Int> = emptyMap(),
) {
    var showOther by rememberSaveable(query) { mutableStateOf(false) }
    val preferChinese = query.hasHanTitle()
    val (best, related, pending, other) = androidx.compose.runtime.remember(results, chapterCounts, preferChinese) {
        catalogRows(results, chapterCounts, preferChinese)
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (best.isNotEmpty()) ManyuWorkRow("最符合", best, onOpen, chapterCounts, preferChinese)
        if (related.isNotEmpty()) ManyuWorkRow("相关作品", related, onOpen, chapterCounts, preferChinese)
        if (pending.isNotEmpty()) ManyuWorkRow("章节待确认", pending, onOpen, chapterCounts, preferChinese)
        val onlyOther = best.isEmpty() && related.isEmpty() && pending.isEmpty()
        if (other.isNotEmpty()) {
            if (showOther || onlyOther) ManyuWorkRow("其他结果", other, onOpen, chapterCounts)
            if (!onlyOther) TextButton(onClick = { showOther = !showOther }, Modifier.padding(horizontal = 20.dp)) {
                Text(if (showOther) "收起其他结果" else "查看其他结果（${other.size}）")
            }
        }
    }
}
