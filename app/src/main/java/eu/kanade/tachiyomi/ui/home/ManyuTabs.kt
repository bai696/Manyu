package eu.kanade.tachiyomi.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.TabOptions
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.GlobalSearchScreen
import eu.kanade.tachiyomi.ui.download.DownloadQueueScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import kotlinx.coroutines.launch
import tachiyomi.domain.manga.model.asMangaCover

/** Display-only projection. IDs and covers always originate in the upstream database. */
data class ManyuBookUi(val id: Long, val title: String, val cover: Any?, val progress: String? = null)

data object ManyuHomeTab : Tab {
    override val options: TabOptions
        @Composable get() = TabOptions(index = 0u, title = "首页")

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = androidx.compose.ui.platform.LocalContext.current
        val scope = rememberCoroutineScope()
        val model = metroViewModel<ManyuViewModel>()
        val history by model.history.collectAsStateWithLifecycle()
        val error by model.error.collectAsStateWithLifecycle()
        var resumeError by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) { (context as? MainActivity)?.ready = true }
        val recent = history.distinctBy { it.mangaId }.take(5)
        val catalogue by model.catalogue.collectAsStateWithLifecycle()
        ManyuHomeContent(
            recent = recent.map { ManyuBookUi(it.mangaId, it.title, it.coverData, if (it.chapterNumber >= 0) "第 "+it.chapterNumber.toString().removeSuffix(".0")+" 章" else null) },
            error = error ?: resumeError,
            catalogue = catalogue,
            onCatalogueBatch = model::changeCatalogueBatch,
            onCatalogueMore = model::showMoreCatalogue,
            onCatalogueRetry = model::retryCatalogue,
            onCatalogueBook = { navigator.push(MangaScreen(it, true)) },
            onSearch = { navigator.push(GlobalSearchScreen()) },
            onBook = { navigator.push(MangaScreen(it)) },
            onResume = { id ->
                val entry = recent.firstOrNull { it.mangaId == id }
                if (entry != null) scope.launch {
                    runCatching { model.resume(entry.mangaId, entry.chapterId) }
                        .onSuccess { chapter ->
                            if (chapter != null) context.startActivity(ReaderActivity.newIntent(context, chapter.mangaId, chapter.id))
                            else resumeError = "暂无可继续阅读的章节，请进入详情查看"
                        }.onFailure { resumeError = "无法恢复章节，请进入详情重试" }
                }
            },
        )
    }
}

/** Production content separated from navigation so empty/data states can be rendered directly. */
@Composable
internal fun ManyuHomeContent(
    recent: List<ManyuBookUi>, error: String? = null,
    onSearch: () -> Unit, onBook: (Long) -> Unit, onResume: (Long) -> Unit,
    catalogue: ManyuCatalogue = ManyuCatalogue(),
    onCatalogueBatch: () -> Unit = {},
    onCatalogueMore: () -> Unit = {},
    onCatalogueRetry: () -> Unit = {},
    onCatalogueBook: (Long) -> Unit = onBook,
) {
    LazyColumn(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding(),
        contentPadding = PaddingValues(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        item { Column { ManyuPageHeader("漫屿"); Box(Modifier.padding(horizontal = 20.dp)) { ManyuSearchEntry(onSearch) } } }
        if (error != null) item { Text(error, Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error) }
        if (recent.isNotEmpty()) {
            item { ManyuSectionHeading("继续阅读") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(recent, key = { it.id }) { entry ->
                        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface) {
                            Row(Modifier.width(222.dp).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                MangaCover.Book(data = entry.cover, modifier = Modifier.width(52.dp), contentDescription = entry.title, shape = RoundedCornerShape(6.dp), onClick = { onBook(entry.id) })
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                                    if (entry.progress != null) Text(entry.progress, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    TextButton(onClick = { onResume(entry.id) }, contentPadding = PaddingValues(horizontal = 0.dp)) { Text("继续阅读  ›") }
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            ManyuCatalogueContent(catalogue, onCatalogueRetry, onCatalogueBatch, onCatalogueMore, onCatalogueBook)
        }

    }
}

data object ManyuShelfTab : Tab {
    override val options: TabOptions
        @Composable get() = TabOptions(index = 2u, title = "书架")

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val model = metroViewModel<ManyuViewModel>()
        val library by model.library.collectAsStateWithLifecycle()
        val error by model.error.collectAsStateWithLifecycle()
        var query by rememberSaveable { mutableStateOf("") }
        var filter by rememberSaveable { mutableIntStateOf(0) }
        var reverse by rememberSaveable { mutableStateOf(false) }
        val context = androidx.compose.ui.platform.LocalContext.current
        val scope = rememberCoroutineScope()
        var resumeError by rememberSaveable { mutableStateOf<String?>(null) }
        val filtered = library.filter {
            it.manga.title.contains(query, ignoreCase = true) && when (filter) {
                1 -> it.lastRead != null && it.readCount < it.totalChapters
                2 -> it.totalChapters > 0 && it.readCount >= it.totalChapters
                3 -> model.downloaded(it.manga)
                else -> true
            }
        }.sortedBy { it.manga.title }.let { if (reverse) it.reversed() else it }
        ManyuShelfContent(
            books = filtered.map { ManyuBookUi(it.id, it.manga.title, it.manga.asMangaCover(), if (it.totalChapters > 0) "已读 "+it.readCount+"/"+it.totalChapters+" 章" else "暂无章节") },
            libraryEmpty = library.isEmpty(), query = query, filter = filter, reverse = reverse, error = error ?: resumeError,
            onQuery = { query = it }, onFilter = { filter = it }, onSort = { reverse = !reverse },
            onDownloads = { navigator.push(DownloadQueueScreen) }, onBook = { navigator.push(MangaScreen(it)) },
            onResume = { id -> scope.launch {
                runCatching { model.startOrResume(id) }.onSuccess { chapter ->
                    if (chapter != null) context.startActivity(ReaderActivity.newIntent(context, chapter.mangaId, chapter.id))
                    else navigator.push(MangaScreen(id))
                }.onFailure { resumeError = "无法恢复章节，请进入详情重试" }
            } },
        )
    }
}

@Composable
fun ManyuShelfContent(
    books: List<ManyuBookUi>, libraryEmpty: Boolean, query: String, filter: Int, reverse: Boolean, error: String? = null,
    onQuery: (String) -> Unit, onFilter: (Int) -> Unit, onSort: () -> Unit, onDownloads: () -> Unit, onBook: (Long) -> Unit,
    onResume: (Long) -> Unit = onBook,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        ManyuPageHeader("私人书架") { TextButton(onClick = onDownloads) { Text("下载") } }
        OutlinedTextField(value = query, onValueChange = onQuery, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp), placeholder = { Text("搜索书架中的漫画") }, singleLine = true, shape = RoundedCornerShape(14.dp))
        LazyRow(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(listOf("全部", "正在阅读", "已读完", "已下载").withIndex().toList()) { (index, label) ->
                FilterChip(selected = filter == index, onClick = { onFilter(index) }, label = { Text(label) }, shape = RoundedCornerShape(10.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("共 "+books.size+" 部", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onSort) { Text(if (reverse) "标题 ↓" else "标题 ↑") }
        }
        if (error != null) Text(error, Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error)
        if (books.isEmpty()) ManyuEmptyState(if (libraryEmpty) "书架还空着" else "没有找到漫画", if (libraryEmpty) "遇见喜欢的故事，收藏后就会出现在这里。" else "试试其他关键词或筛选条件。")
        else LazyVerticalGrid(columns = GridCells.Fixed(3), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            items(books, key = { it.id }) { book -> ManyuBookCard(book.title, book.cover, book.progress, onResume = { onResume(book.id) }) { onBook(book.id) } }
        }
    }
}
