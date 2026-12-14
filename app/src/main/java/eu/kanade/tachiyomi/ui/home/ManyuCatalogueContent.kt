package eu.kanade.tachiyomi.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.work.ManyuWorkRow

@Composable
internal fun ManyuCatalogueContent(
    catalogue: ManyuCatalogue,
    onRetry: () -> Unit,
    onChangeBatch: () -> Unit,
    onMore: () -> Unit,
    onBook: (Long) -> Unit,
) {
    val sections = remember(catalogue.pages) { recommendationSections(catalogue.pages) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (catalogue.loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
        }
        if (catalogue.failures > 0) {
            Text(
                "部分目录未能更新",
                Modifier.padding(horizontal = 20.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (sections.isEmpty() && !catalogue.loading) {
            when {
                catalogue.failures > 0 -> ManyuEmptyState("漫画目录加载失败", "请检查来源或网络连接。")
                catalogue.sourceCount == 0 -> ManyuEmptyState(
                    "暂无精选作品", "当前没有可用的在线目录。",
                )
                else -> ManyuEmptyState("这批目录暂无漫画", "可以刷新目录或换一批。")
            }
        }
        sections.forEach { section ->
            ManyuWorkRow(section.title, section.works.take(catalogue.visibleCount), { onBook(it.id) })
        }
        if (catalogue.sourceCount > 0 || catalogue.failures > 0) {
            Row(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(enabled = !catalogue.loading, onClick = onRetry) { Text("刷新") }
                if (catalogue.canChangeBatch) TextButton(onClick = onChangeBatch) { Text("换一批") }
                if (sections.any { it.works.size > catalogue.visibleCount }) TextButton(onClick = onMore) { Text("更多") }
            }
        }
    }
}
