package eu.kanade.tachiyomi.ui.home

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.android.tools.screenshot.PreviewTest
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.ManyuSearchResults
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.rankSearchWorks
import eu.kanade.tachiyomi.ui.work.WorkVariant
import kotlinx.coroutines.flow.flowOf
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.Source

// Exact production empty states: no invented books, covers or source capabilities.
@PreviewTest
@Preview(name = "home_day", widthDp = 393, heightDp = 750, showBackground = true)
@Composable
fun ManyuHomeEmptyScreenshot() = TachiyomiPreviewTheme {
    ManyuHomeContent(emptyList(), onSearch = {}, onBook = {}, onResume = {})
}

@PreviewTest
@Preview(name = "discover_night", widthDp = 393, heightDp = 750, uiMode = 0x20, showBackground = true)
@Composable
fun ManyuDiscoverEmptyScreenshot() = TachiyomiPreviewTheme {
    eu.kanade.presentation.browse.GlobalSearchScreen(
        state = eu.kanade.tachiyomi.ui.browse.source.globalsearch.SearchViewModel.State(searchQuery = ""),
        navigateUp = null,
        browseCategory = { flowOf(ManyuCategoryResults(loading = false)) },
        onChangeSearchQuery = {},
        onSearch = {},
        onClearHistory = {},
        onClickItem = {},
    )
}

@PreviewTest
@Preview(name = "shelf_narrow", widthDp = 320, heightDp = 750, fontScale = 1.3f, showBackground = true)
@Composable
fun ManyuShelfEmptyScreenshot() = TachiyomiPreviewTheme {
    ManyuShelfContent(emptyList(), true, "", 0, false, onQuery = {}, onFilter = {}, onSort = {}, onDownloads = {}, onBook = {})
}

// Synthetic data for host-only previews.
private fun fixturePages(): List<CataloguePage> = listOf(CatalogueFeed.Popular, CatalogueFeed.Latest)
    .mapIndexed { index, feed ->
        val source = Source(-100L - index, "zh", "示例扩展 " + (index + 1), feed == CatalogueFeed.Latest, isStub = false)
        val books = (1..40).map { n ->
            Manga.create().copy(
                id = index * 100L + n,
                source = source.id,
                url = "/sample/$index/$n",
                title = "示例作品 $n",
                author = "示例作者",
            )
        }
        CataloguePage(source, feed, books)
    }

@PreviewTest
@Preview(name = "home_catalogue_narrow", widthDp = 320, heightDp = 750, fontScale = 1.3f, uiMode = 0x20, showBackground = true)
@Composable
fun ManyuHomeCatalogueScreenshot() = TachiyomiPreviewTheme {
    ManyuHomeContent(
        emptyList(),
        onSearch = {}, onBook = {}, onResume = {},
        catalogue = ManyuCatalogue(pages = fixturePages(), sourceCount = 3, failures = 1),
    )
}

@PreviewTest
@Preview(name = "home_catalogue_error", widthDp = 393, heightDp = 750, showBackground = true)
@Composable
fun ManyuHomeCatalogueErrorScreenshot() = TachiyomiPreviewTheme {
    ManyuHomeContent(
        emptyList(),
        onSearch = {}, onBook = {}, onResume = {},
        catalogue = ManyuCatalogue(sourceCount = 3, failures = 3),
    )
}

@PreviewTest
@Preview(name = "search_works_day", widthDp = 393, heightDp = 650, showBackground = true)
@Composable
fun ManyuSearchWorksScreenshot() = TachiyomiPreviewTheme {
    androidx.compose.material3.Surface {
        val variants = fixturePages().flatMap { page ->
            page.books.map { WorkVariant(page.source.id, page.source.name, page.source.lang, it) }
        }
        ManyuSearchResults("示例作品 1", rankSearchWorks("示例作品 1", variants), onOpen = {})
    }
}

@PreviewTest
@Preview(name = "shelf_books_narrow", widthDp = 320, heightDp = 750, fontScale = 1.3f, showBackground = true, uiMode = 0x20)
@Composable
fun ManyuShelfBooksScreenshot() = TachiyomiPreviewTheme {
    ManyuShelfContent((1L..6L).map { ManyuBookUi(it, "渲染测试：很长的漫画标题 $it", null, "已读 3/12 章") }, false, "", 0, false, onQuery = {}, onFilter = {}, onSort = {}, onDownloads = {}, onBook = {})
}

@PreviewTest
@Preview(name = "detail_actions_day", widthDp = 393, heightDp = 200, showBackground = true)
@Composable
fun ManyuDetailActionsScreenshot() = TachiyomiPreviewTheme {
    androidx.compose.material3.Surface {
        eu.kanade.presentation.manga.components.ManyuDetailActions(true, true, true, {}, {}, {}, {})
    }
}

@PreviewTest
@Preview(name = "reader_controls_night", widthDp = 393, heightDp = 100, showBackground = true, uiMode = 0x20)
@Composable
fun ManyuReaderControlsScreenshot() = TachiyomiPreviewTheme {
    androidx.compose.material3.Surface {
        eu.kanade.presentation.reader.appbars.ReaderBottomBar(
            eu.kanade.tachiyomi.ui.reader.setting.ReadingMode.RIGHT_TO_LEFT, {},
            eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation.PORTRAIT, {}, false, {}, {},
        )
    }
}
