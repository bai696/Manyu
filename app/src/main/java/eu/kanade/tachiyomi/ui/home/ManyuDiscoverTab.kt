package eu.kanade.tachiyomi.ui.home

import androidx.compose.runtime.Composable
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.ui.browse.BrowseTab
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.ManyuUnifiedSearch
import eu.kanade.tachiyomi.ui.history.HistoryTab

data object ManyuDiscoverTab : Tab {
    override val options: TabOptions
        @Composable get() = TabOptions(index = 1u, title = "搜索")

    @Composable
    override fun Content() = ManyuUnifiedSearch()
}

data object ManyuSourcesScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        BrowseTab.Content(navigateUp = if (navigator.canPop) ({ navigator.pop(); Unit }) else null)
    }
}
data object ManyuHistoryScreen : Screen() { @Composable override fun Content() = HistoryTab.Content() }
