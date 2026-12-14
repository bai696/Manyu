package eu.kanade.tachiyomi.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import eu.kanade.presentation.util.isTabletUi
import eu.kanade.tachiyomi.ui.more.MoreTab
import eu.kanade.tachiyomi.BuildConfig
import dev.zacsweers.metrox.viewmodel.metroViewModel
import tachiyomi.presentation.core.util.collectAsState
import eu.kanade.domain.ui.model.ThemeMode
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.more.settings.screen.SettingsAppearanceScreen
import eu.kanade.presentation.util.LocalBackPress
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.download.DownloadQueueScreen
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Settings

/** The original database/navigation remain authoritative; this is only a presentation layer. */
@Composable
fun ManyuProfile() {
    val navigator = LocalNavigator.currentOrThrow
    val tabNavigator = LocalTabNavigator.current
    val preferences = LocalContext.current.appGraph.uiPreferences
    val mode by preferences.themeMode.collectAsState()
    val model = metroViewModel<ManyuViewModel>()
    val history by model.history.collectAsStateWithLifecycle()
    val recent = history.distinctBy { it.mangaId }.take(3)
    ManyuProfileContent(
        dark = isSystemInDarkTheme(),
        themeMode = mode,
        showBottomBar = !isTabletUi(),
        onTabSelect = { tabNavigator.current = when (it) { 0 -> ManyuHomeTab; 1 -> ManyuDiscoverTab; 2 -> ManyuShelfTab; else -> MoreTab } },
        onThemeChange = { preferences.themeMode.set(it); setAppCompatDelegateThemeMode(it) },
        onHistory = { navigator.push(ManyuHistoryScreen) },
        onDownloads = { navigator.push(DownloadQueueScreen) },
        onSources = { navigator.push(ManyuSourcesScreen) },
        onAppearance = { navigator.push(ManyuAppearanceScreen) },
        onSettings = { navigator.push(SettingsScreen()) },
        onAbout = { navigator.push(SettingsScreen(SettingsScreen.Destination.About)) },
        historyAccessory = {
            if (recent.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy((-9).dp)) {
                    recent.reversed().forEach { entry ->
                        MangaCover.Book(
                            data = entry.coverData,
                            modifier = Modifier.width(30.dp).height(40.dp),
                            contentDescription = entry.title,
                            shape = RoundedCornerShape(7.dp),
                        )
                    }
                }
            }
        },
    )
}

private data class ProfilePalette(val backdrop: Color, val panel: Color, val ink: Color, val secondary: Color, val accent: Color, val line: Color)

private fun profilePalette(dark: Boolean) = if (dark) {
    ProfilePalette(Color(0xFF191A32), Color(0xED30304C), Color(0xFFF6F3FC), Color(0xFFD2CDDF), Color(0xFFD8AFF5), Color(0xFF48455E))
} else {
    ProfilePalette(Color(0xFFDCEBFA), Color(0xF5F8F8FF), Color(0xFF191C29), Color(0xFF505163), Color(0xFF782DC0), Color(0xFFE1E1EE))
}

/** Stateless production UI, also used by previews. No fabricated books, counts or account. */
@Composable
internal fun ManyuProfileContent(
    dark: Boolean,
    themeMode: ThemeMode,
    onThemeChange: (ThemeMode) -> Unit,
    onHistory: () -> Unit,
    onDownloads: () -> Unit,
    onSources: () -> Unit,
    onAppearance: () -> Unit,
    onSettings: () -> Unit,
    onAbout: () -> Unit,
    historyAccessory: @Composable () -> Unit = {},
    showBottomBar: Boolean = true,
    onTabSelect: (Int) -> Unit = {},
) {
    val colors = profilePalette(dark)
    Column(Modifier.fillMaxSize().background(colors.backdrop)) {
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val landscape = if (dark) R.drawable.manyu_lake_night else R.drawable.manyu_lake_day
        // Two natural crops joined into the page; never stretch the square asset full-screen.
        Box(Modifier.fillMaxWidth().height(200.dp).align(Alignment.TopCenter)) {
            val skyline = if (dark) R.drawable.manyu_profile_sky_night else R.drawable.manyu_profile_sky_day
            Image(painterResource(skyline), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color.Transparent, 0.9f to Color.Transparent, 1f to colors.backdrop)))
        }
        Box(Modifier.fillMaxWidth().height(170.dp).align(Alignment.BottomCenter)) {
            Image(painterResource(landscape), null, Modifier.fillMaxSize(), alignment = Alignment.BottomCenter, contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to colors.backdrop, 0.32f to colors.backdrop.copy(alpha = 0.1f), 1f to Color.Transparent)))
        }
        val headerHeight = (maxHeight * 0.25f).coerceIn(145.dp, 178.dp)
        Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
            Column(Modifier.fillMaxWidth().height(headerHeight).padding(start = 6.dp, top = 13.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    ProfileGlyph("boat", if (dark) Color(0xFFB98BEA) else Color(0xFFA265DF), Modifier.size(29.dp))
                    Text("漫屿", color = colors.ink, fontSize = 21.sp, fontWeight = FontWeight.Medium)
                }
                Text("我的", Modifier.padding(top = 13.dp), color = colors.ink, fontSize = 27.sp, fontWeight = FontWeight.Bold)
                Box(Modifier.padding(top = 7.dp).size(29.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.accent))
            }
            ProfileGroup(colors) {
                ProfileRow("history", "阅读历史", "查看最近阅读的漫画", colors, onHistory, accessory = historyAccessory)
                ProfileDivider(colors)
                ProfileRow("download", "离线下载", "管理已下载的漫画", colors, onDownloads)
                ProfileDivider(colors)
                ProfileRow("layers", "漫画源管理", "添加、删除或编辑漫画源", colors, onSources)
            }
            Spacer(Modifier.height(14.dp))
            ProfileGroup(colors) {
                val stacked = this@BoxWithConstraints.maxWidth < 360.dp || LocalDensity.current.fontScale > 1.15f
                if (stacked) {
                    ProfileRow("palette", "外观设置", "主题、深浅色与界面风格", colors, onAppearance, showChevron = false)
                    ThemeSelector(themeMode, onThemeChange, colors, Modifier.align(Alignment.End).padding(end = 12.dp, bottom = 6.dp))
                } else {
                    ProfileRow("palette", "外观设置", "主题与界面风格", colors, onAppearance, showChevron = false, accessory = { ThemeSelector(themeMode, onThemeChange, colors) })
                }
                ProfileDivider(colors)
                ProfileRow("settings", "设置", "阅读、外观与应用设置", colors, onSettings)
                ProfileDivider(colors)
                ProfileRow("info", "关于漫屿", "版本信息、开源许可与致谢", colors, onAbout, accessory = { Text("v" + BuildConfig.VERSION_NAME.substringBefore("-"), color = colors.secondary, fontSize = 11.sp) })
            }
            Spacer(Modifier.height(112.dp))
        }
    }
    if (showBottomBar) ProfileBottomBar(colors, onTabSelect)
    }
}

@Composable
private fun ProfileGroup(colors: ProfilePalette, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.panel).border(0.5.dp, colors.line.copy(alpha = 0.25f), RoundedCornerShape(16.dp)).padding(vertical = 4.dp), content = content)
}

@Composable
private fun ProfileDivider(colors: ProfilePalette) {
    Box(Modifier.padding(horizontal = 13.dp).fillMaxWidth().height(0.5.dp).background(colors.line))
}

@Composable
private fun ProfileRow(
    icon: String,
    title: String,
    subtitle: String,
    colors: ProfilePalette,
    onClick: () -> Unit,
    showChevron: Boolean = true,
    accessory: @Composable () -> Unit = {},
) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        ProfileGlyph(icon, colors.accent, Modifier.size(27.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(end = 5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = colors.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = colors.secondary, fontSize = 11.sp, lineHeight = 15.sp)
        }
        accessory()
        if (showChevron) ProfileGlyph("chevron", colors.secondary, Modifier.padding(start = 5.dp).size(15.dp))
    }
}

@Composable
private fun ThemeSelector(mode: ThemeMode, onChange: (ThemeMode) -> Unit, colors: ProfilePalette, modifier: Modifier = Modifier) {
    Row(modifier.clip(RoundedCornerShape(11.dp)).border(1.dp, colors.accent.copy(alpha = 0.25f), RoundedCornerShape(11.dp))) {
        listOf(ThemeMode.DARK to "moon", ThemeMode.LIGHT to "sun", ThemeMode.SYSTEM to "monitor").forEach { (item, glyph) ->
            val label = when (item) { ThemeMode.DARK -> "深色主题"; ThemeMode.LIGHT -> "浅色主题"; ThemeMode.SYSTEM -> "跟随系统" }
            Box(Modifier.size(48.dp, 48.dp).clip(RoundedCornerShape(10.dp)).background(if (mode == item) colors.accent.copy(alpha = 0.2f) else Color.Transparent).semantics { contentDescription = label }.selectable(selected = mode == item, role = Role.RadioButton, onClick = { onChange(item) }), contentAlignment = Alignment.Center) {
                ProfileGlyph(glyph, if (mode == item) colors.accent else colors.secondary, Modifier.size(22.dp))
            }
        }
    }
}

@Composable
private fun ProfileBottomBar(colors: ProfilePalette, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().background(colors.panel).navigationBarsPadding().padding(top = 7.dp, bottom = 7.dp)) {
        listOf("首页" to "home", "搜索" to "search", "书架" to "books", "我的" to "person").forEachIndexed { index, (label, glyph) ->
            Column(Modifier.weight(1f).heightIn(min = 55.dp).selectable(selected = index == 3, role = Role.Tab, onClick = { onSelect(index) }), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ProfileGlyph(glyph, if (index == 3) colors.accent else colors.ink, Modifier.size(24.dp))
                Text(label, color = if (index == 3) colors.accent else colors.ink, fontSize = 11.sp, fontWeight = if (index == 3) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

/** Small shared line-icon vocabulary, independent of Material's component shapes. */
@Composable
private fun ProfileGlyph(kind: String, color: Color, modifier: Modifier = Modifier) {
    if (kind == "settings") {
        Icon(MaterialSymbols.Rounded.Settings, contentDescription = null, modifier = modifier, tint = color)
        return
    }
    Canvas(modifier) {
        val u = size.width / 24f
        val stroke = Stroke(1.7f * u, cap = StrokeCap.Round)
        fun line(x: Float, y: Float, x2: Float, y2: Float) = drawLine(color, Offset(x*u,y*u), Offset(x2*u,y2*u), 1.7f*u, StrokeCap.Round)
        fun path(vararg points: Pair<Float, Float>) { val p = Path(); points.forEachIndexed { i, v -> if (i == 0) p.moveTo(v.first*u,v.second*u) else p.lineTo(v.first*u,v.second*u) }; drawPath(p,color, style=stroke) }
        when (kind) {
            "boat" -> { val hull=Path(); hull.moveTo(1*u,18*u); hull.cubicTo(7*u,15*u,18*u,16*u,23*u,19*u); hull.cubicTo(16*u,24*u,5*u,23*u,1*u,18*u); drawPath(hull,color); line(12f,1f,12f,17f); val sail=Path(); sail.moveTo(10*u,3*u); sail.cubicTo(4*u,3*u,2*u,8*u,2*u,14*u); sail.lineTo(10*u,12*u); sail.close(); drawPath(sail,color); val right=Path(); right.moveTo(14*u,3*u); right.cubicTo(20*u,4*u,22*u,8*u,22*u,15*u); right.lineTo(14*u,12*u); right.close(); drawPath(right,color) }
            "home" -> { path(2f to 11f,12f to 2f,22f to 11f); path(5f to 10f,5f to 22f,10f to 22f,10f to 15f,15f to 15f,15f to 22f,20f to 22f,20f to 10f) }
            "search" -> { drawCircle(color,8*u,Offset(10*u,10*u),style=stroke); line(16f,16f,22f,22f) }
            "books" -> { drawRoundRect(color,Offset(2*u,2*u),Size(5*u,20*u),CornerRadius(u,u),style=stroke); drawRoundRect(color,Offset(10*u,2*u),Size(5*u,20*u),CornerRadius(u,u),style=stroke); path(17f to 3f,20f to 2f,24f to 21f,21f to 22f,17f to 3f) }
            "person" -> { drawCircle(color,4.7f*u,Offset(12*u,6*u)); val p=Path(); p.moveTo(3*u,23*u); p.cubicTo(2*u,9*u,22*u,9*u,21*u,23*u); p.close(); drawPath(p,color) }
            "history" -> { drawArc(color, -205f, 305f, false, Offset(3*u,3*u), Size(18*u,18*u), style=stroke); path(1f to 7f, 2f to 12f, 7f to 10f); path(12f to 6f,12f to 12f,16f to 14f) }
            "download" -> { path(3f to 16f,3f to 21f,21f to 21f,21f to 16f); line(12f,2f,12f,16f); path(7f to 11f,12f to 16f,17f to 11f) }
            "layers" -> { path(2f to 8f,12f to 3f,22f to 8f,12f to 13f,2f to 8f); path(2f to 13f,12f to 18f,22f to 13f); path(2f to 18f,12f to 23f,22f to 18f) }
            "info" -> { drawCircle(color,10*u,style=stroke); line(12f,10f,12f,18f); drawCircle(color,1*u,Offset(12*u,6*u)) }
            "chevron" -> path(9f to 5f,16f to 12f,9f to 19f)
            "sun" -> { drawCircle(color,4*u,style=stroke); for(i in 0..7) { val a=i*Math.PI/4; line((12+7*kotlin.math.cos(a)).toFloat(),(12+7*kotlin.math.sin(a)).toFloat(),(12+10*kotlin.math.cos(a)).toFloat(),(12+10*kotlin.math.sin(a)).toFloat()) } }
            "moon" -> { val p=Path(); p.moveTo(14*u,2*u); p.cubicTo(2*u,1*u,0*u,20*u,13*u,22*u); p.cubicTo(18*u,23*u,22*u,19*u,22*u,16*u); p.cubicTo(12*u,20*u,7*u,9*u,14*u,2*u); drawPath(p,color,style=stroke) }
            "monitor" -> { drawRoundRect(color,Offset(2*u,3*u),Size(20*u,14*u),CornerRadius(u,u),style=stroke); line(12f,17f,12f,21f); line(7f,22f,17f,22f) }
            else -> { val p=Path(); p.moveTo(12*u,2*u); p.cubicTo(-2*u,2*u,-2*u,21*u,10*u,22*u); p.cubicTo(15*u,23*u,10*u,17*u,15*u,16*u); p.cubicTo(27*u,17*u,24*u,2*u,12*u,2*u); drawPath(p,color,style=stroke); listOf(7f to 7f,13f to 5f,18f to 8f,6f to 13f).forEach { drawCircle(color,1.1f*u,Offset(it.first*u,it.second*u)) } }
        }
    }
}

@Preview(name = "Profile · day", widthDp = 393, heightDp = 750, showBackground = true)
@Composable
private fun ProfileDayPreview() { ProfilePreview(false) }

@Preview(name = "Profile · night", widthDp = 393, heightDp = 750, showBackground = true)
@Composable
private fun ProfileNightPreview() { ProfilePreview(true) }

@Composable
private fun ProfilePreview(dark: Boolean) {
    MaterialTheme { ManyuProfileContent(dark, if (dark) ThemeMode.DARK else ThemeMode.LIGHT, {}, {}, {}, {}, {}, {}, {}) }
}

private data object ManyuAppearanceScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        CompositionLocalProvider(LocalBackPress provides { navigator.pop(); Unit }) { SettingsAppearanceScreen.Content() }
    }
}
