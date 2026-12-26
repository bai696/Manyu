package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.tachiyomi.ui.home.ManyuViewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.browse.GlobalSearchScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import tachiyomi.presentation.core.screens.LoadingScreen

class GlobalSearchScreen(
    val searchQuery: String = "",
    private val extensionFilter: String? = null,
) : Screen() {

    @Composable
    override fun Content() = ManyuUnifiedSearch(searchQuery, extensionFilter, canNavigateUp = true)
}

@Composable
internal fun ManyuUnifiedSearch(
    searchQuery: String = "",
    extensionFilter: String? = null,
    canNavigateUp: Boolean = false,
) {
    val navigator = LocalNavigator.currentOrThrow

    val viewModel =
        assistedMetroViewModel<GlobalSearchViewModel, GlobalSearchViewModel.Factory> {
            create(initialQuery = searchQuery, initialExtensionFilter = extensionFilter)
        }
    LaunchedEffect(viewModel) { viewModel.refreshSearchHistory() }
    val state by viewModel.state.collectAsState()
    var showSingleLoadingScreen by remember {
        mutableStateOf(searchQuery.isNotEmpty() && !extensionFilter.isNullOrEmpty() && state.total == 1)
    }

    if (showSingleLoadingScreen) {
        LoadingScreen()

        LaunchedEffect(state.items) {
            when (val result = state.items.values.singleOrNull()) {
                SearchItemResult.Loading -> return@LaunchedEffect
                is SearchItemResult.Success -> {
                    val manga = result.result.singleOrNull()
                    if (manga != null) {
                        navigator.replace(MangaScreen(manga.id, true))
                    } else {
                        // Backoff to result screen
                        showSingleLoadingScreen = false
                    }
                }
                else -> showSingleLoadingScreen = false
            }
        }
    } else {
        val model = metroViewModel<ManyuViewModel>()
        GlobalSearchScreen(
            state = state,
            navigateUp = if (canNavigateUp) ({ navigator.pop(); Unit }) else null,
            browseCategory = if (state.submittedQuery.isBlank() && extensionFilter == null) model::browseCategory else null,
            onChangeSearchQuery = viewModel::updateSearchQuery,
            onSearch = viewModel::submitSearch,
            onExpandToAllSources = viewModel::expandSearchToAllSources,
            onClearHistory = viewModel::clearSearchHistory,
            onClickItem = { navigator.push(MangaScreen(it.id, true)) },
        )
    }
}
