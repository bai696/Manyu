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
                    title = { Text("AI 视觉漫画翻译") },
                    navigationIcon = { TextButton(onClick = { back?.invoke() }) { Text("返回") } },
                )
            },
        ) { insets ->
            Column(
                Modifier.padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("默认直连视觉 API · 编号打标（Set-of-Mark）+ 作品记忆", style = MaterialTheme.typography.titleMedium)
                Text("无需电脑端，在阅读器长按页面或点底栏翻译按钮即可配置 OpenAI 兼容视觉 API（如阿里云百炼 Qwen-VL、智谱 GLM-4.6V、OpenAI 等）。默认使用本地漫画检测模型先找框编号，再交给视觉模型按编号直译，大幅减少漏框、偏框与拟声词误译。")
                Text("支持按页/整章一键切回原图与译文，底栏可按作品开启自动翻译和预翻译（支持 1～6 页并发）。完整译文缓存在本机应用数据中，长按页面可单独重新翻译。如需复用 ChatGPT 套餐额度，也可在弹窗顶部切换为「电脑 GPT 助手」。")
                Text("在漫画详情的「本作译名与设定」中可配置固定译名、作品背景与人物备注，并开启「作品自动记忆」与「后台集中记忆」，实现跨话人名统一、人物档案整理与剧情摘要。")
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
