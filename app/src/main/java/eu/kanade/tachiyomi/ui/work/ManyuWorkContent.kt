package eu.kanade.tachiyomi.ui.work

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.home.ManyuBookCard
import eu.kanade.tachiyomi.ui.home.ManyuSectionHeading
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover

@Composable
internal fun ManyuWorkRow(
    title: String,
    works: List<ManyuWork>,
    onOpen: (Manga) -> Unit,
    chapterCounts: Map<String, Int> = emptyMap(),
    preferChinese: Boolean = false,
) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val unverifiedMessage = stringResource(R.string.manyu_source_unverified)
    var opening by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ManyuSectionHeading(title)
        if (opening) LinearProgressIndicator()
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(works, key = {
                val entry = it.representative
                "${entry.sourceId}:${entry.manga.id}:${entry.manga.url}"
            }) { work ->
                val manga = work.representative.manga
                val cover = work.coverVariant.manga
                ManyuBookCard(
                    work.cardTitle(chapterCounts, preferChinese),
                    cover.asMangaCover(),
                    work.variants.singleOrNull()?.let { chapterCounts[it.chapterCountKey] }?.let { "收录 $it 话" },
                    Modifier.width(108.dp),
                ) {
                    if (!opening) {
                        if (navigator == null) {
                            onOpen(manga)
                        } else {
                            val origin = navigator.lastItem
                            opening = true
                            scope.launch {
                                try {
                                    val selected = try {
                                        context.appGraph.selectManyuSource.select(work, chapterCounts)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        null
                                    }
                                    if (navigator.lastItem != origin) return@launch
                                    if (work.variants.size == 1 && selected?.opening == null) {
                                        onOpen(manga)
                                        return@launch
                                    }
                                    if (selected == null) {
                                        context.toast(unverifiedMessage)
                                        return@launch
                                    }
                                    if (!work.possibleMatch && !selected.verified) context.toast(unverifiedMessage)
                                    navigator.push(
                                        MangaScreen(
                                            selected.candidate.manga.id,
                                            true,
                                            opening = selected.opening,
                                        ),
                                    )
                                } finally {
                                    opening = false
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
