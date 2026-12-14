// SPDX-License-Identifier: GPL-3.0-only
package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.util.LocalBackPress
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.translation.ManyuTranslation
import kotlinx.coroutines.launch

object ManyuTranslationScreen : Screen() {

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val back = LocalBackPress.current
        val translation = remember(context) { ManyuTranslation(context) }
        val scope = rememberCoroutineScope()
        var keySaved by remember(translation) { mutableStateOf(translation.hasKey()) }
        var message by remember { mutableStateOf("") }
        var cacheBytes by remember { mutableStateOf(0L) }
        var confirmClear by remember { mutableStateOf(false) }

        LaunchedEffect(translation) { cacheBytes = translation.cacheBytes() }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("GPT 漫画翻译") },
                    navigationIcon = { TextButton(onClick = { back?.invoke() }) { Text("返回") } },
                )
            },
        ) { insets ->
            Column(
                Modifier.padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("记忆版 7 · 仅使用电脑 GPT", style = MaterialTheme.typography.titleMedium)
                Text("在阅读器点「GPT 翻译」配对。配对后再点该按钮，会优先读取缓存，未命中时将当前页发给电脑助手，使用 ChatGPT 套餐额度。长按漫画页可更换电脑。")
                Text("点「显示原文」可切回原图。电脑离线时不会改用其他服务。点阅读器底栏的「自动关」可按作品开启自动翻译和预翻译，按页预翻时可延伸至下一章。切到后台暂停提交，回到阅读器继续。自动翻译面板可调 1～6 页并发，首次请与第 7 版电脑助手测试配对。完整译文存入本机应用数据，长按页面可单独重新翻译。")
                Text("在漫画详情的「本作译名与设定」中管理作品记忆。开启后台集中记忆后，会额外发送已译文本进行整理。")
                if (keySaved || cacheBytes > 0) Text("旧版数据（已停用）", style = MaterialTheme.typography.titleMedium)
                if (keySaved) {
                    TextButton(onClick = {
                        translation.forgetLegacyKey()
                        keySaved = translation.hasKey()
                    }) { Text("移除旧版 API Key") }
                }
                if (cacheBytes > 0) {
                    Text("旧版译图缓存 ${cacheBytes / 1024} KB")
                    TextButton(onClick = { confirmClear = true }) { Text("清除旧版译图缓存") }
                }
                if (message.isNotEmpty()) Text(message)
            }
        }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("清除译图缓存？") },
                text = { Text("只清除旧版译图。GPT 缓存和作品记忆会保留。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmClear = false
                        scope.launch {
                            val cleared = translation.clearCache()
                            cacheBytes = translation.cacheBytes()
                            message = if (cleared) "已清除译图缓存" else "部分缓存尚未清除"
                        }
                    }) { Text("清除") }
                },
                dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            )
        }
    }
}
