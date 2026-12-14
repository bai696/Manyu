package eu.kanade.presentation.manga.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Detail actions delegate to the existing chapter, library, and download handlers. */
@Composable
fun ManyuDetailActions(
    favorite: Boolean, hasProgress: Boolean, canRead: Boolean,
    onRead: () -> Unit, onFirstChapter: () -> Unit, onFavorite: () -> Unit,
    onDownload: (() -> Unit)?,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onRead, enabled = canRead, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(12.dp)) {
            Text(if (hasProgress) "继续阅读" else "开始阅读")
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onFavorite) { Text(if (favorite) "已收藏 ✓" else "+ 收藏") }
            if (onDownload != null) TextButton(onClick = onDownload, enabled = canRead) { Text("下载未读") }
            if (hasProgress) TextButton(onClick = onFirstChapter, enabled = canRead) { Text("返回首章") }
        }
    }
}
