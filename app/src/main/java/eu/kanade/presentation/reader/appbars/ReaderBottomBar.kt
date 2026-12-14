package eu.kanade.presentation.reader.appbars

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import mihon.icons.custommaterialsymbols.CustomMaterialSymbols
import mihon.icons.custommaterialsymbols.rounded.CropOff
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Crop
import mihon.icons.materialsymbols.rounded.Settings

/** Presentation only: all gestures, modes, brightness and persistence stay in the reader engine. */
@Composable
fun ReaderBottomBar(
    readingMode: ReadingMode, onClickReadingMode: () -> Unit,
    orientation: ReaderOrientation, onClickOrientation: () -> Unit,
    cropEnabled: Boolean, onClickCropBorder: () -> Unit,
    onClickSettings: () -> Unit, modifier: Modifier = Modifier,
) {
    Row(modifier, horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        ReaderTool(readingMode.icon, "阅读模式", onClickReadingMode, Modifier.weight(1f))
        ReaderTool(orientation.icon, "屏幕方向", onClickOrientation, Modifier.weight(1f))
        ReaderTool(if (cropEnabled) MaterialSymbols.Rounded.Crop else CustomMaterialSymbols.Rounded.CropOff, if (cropEnabled) "已裁边" else "裁切白边", onClickCropBorder, Modifier.weight(1f))
        ReaderTool(MaterialSymbols.Rounded.Settings, "亮度 / 设置", onClickSettings, Modifier.weight(1f))
    }
}

@Composable
private fun ReaderTool(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier) {
    Column(modifier.clickable(role = Role.Button, onClick = onClick).heightIn(min = 68.dp).padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, Modifier.size(24.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
