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
import eu.kanade.tachiyomi.ui.home.ManyuEmptyState
import eu.kanade.tachiyomi.ui.work.ManyuWorkRow
import eu.kanade.tachiyomi.ui.work.hasHanTitle
import tachiyomi.domain.manga.model.Manga

@Composable
internal fun ManyuSearchResults(
    query: String,
    results: List<SearchWork>,
    onOpen: (Manga) -> Unit,
    chapterCounts: Map<String, Int> = emptyMap(),
    searching: Boolean = false,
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
        if (onlyOther && other.isNotEmpty() && !searching) {
            ManyuEmptyState(
                "未找到标题匹配的作品",
                "图源仅返回了与「$query」标题不匹配的结果，可展开下方列表查看或换一个作品名重试。",
            )
        }
        if (other.isNotEmpty() && (!onlyOther || !searching)) {
            if (showOther) ManyuWorkRow("其他结果", other, onOpen, chapterCounts)
            TextButton(onClick = { showOther = !showOther }, Modifier.padding(horizontal = 20.dp)) {
                Text(if (showOther) "收起其他结果" else "查看图源返回的其他结果（${other.size}）")
            }
        }
    }
}
