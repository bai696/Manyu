package eu.kanade.tachiyomi.ui.home

import androidx.paging.PagingSource
import eu.kanade.domain.source.interactor.GetEnabledSources
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.ui.work.ManyuWork
import eu.kanade.tachiyomi.ui.work.WorkVariant
import eu.kanade.tachiyomi.ui.work.groupWorks
import eu.kanade.tachiyomi.ui.work.normalizedWords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tachiyomi.data.source.NoResultsException
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.model.Source
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal

private val genreFields = setOf("genre", "genres", "题材", "类型", "漫画类型", "分类", "漫画分类")
private val originFields = setOf("country", "country of origin", "origin", "region", "地区", "漫画地区", "产地", "国家", "漫画来源")
private val statusFields = setOf("status", "publication status", "发行状态", "连载状态", "作品状态", "状态", "进度")

/** Mutates only an explicit option in the extension's native filter list. */
internal fun FilterList.selectCategory(category: ManyuCategory): Boolean {
    fun matches(field: String, option: String): Boolean = when (category) {
        ManyuCategory.Japanese, ManyuCategory.Chinese, ManyuCategory.Korean -> when (field) {
            in originFields -> category.matchesLabel(option) || normalizedWords(option) == when (category) {
                ManyuCategory.Japanese -> "japan"
                ManyuCategory.Chinese -> "china"
                else -> "korea"
            }
            in genreFields -> normalizedWords(option) in when (category) {
                ManyuCategory.Japanese -> setOf("日漫", "日本漫画", "japanese manga")
                ManyuCategory.Chinese -> setOf("国漫", "国产漫画", "中国漫画", "chinese comics", "manhua")
                else -> setOf("韩漫", "韩国漫画", "korean comics", "manhwa")
            }
            else -> false
        }
        ManyuCategory.Ongoing -> field in statusFields &&
            normalizedWords(option) in setOf("连载", "连载中", "ongoing", "publishing")
        ManyuCategory.Completed -> field in statusFields &&
            normalizedWords(option) in setOf("完结", "已完结", "completed", "finished")
        else -> field in genreFields && category.matchesLabel(option)
    }

    return any { filter ->
        val field = normalizedWords(filter.name)
        when (filter) {
            is Filter.Select<*> -> {
                val index = filter.values.indexOfFirst { matches(field, it.toString()) }
                if (index >= 0) filter.state = index
                index >= 0
            }
            is Filter.Group<*> -> filter.state.any { option ->
                when {
                    option is Filter.CheckBox && matches(field, option.name) -> {
                        option.state = true
                        true
                    }
                    option is Filter.TriState && matches(field, option.name) -> {
                        option.state = Filter.TriState.STATE_INCLUDE
                        true
                    }
                    else -> false
                }
            }
            else -> false
        }
    }
}

internal data class ManyuCategoryResults(
    val loading: Boolean = true,
    val works: List<ManyuWork> = emptyList(),
    val queried: Int = 0,
    val unsupported: Int = 0,
    val failed: Int = 0,
) {
    val emptyTitle: String
        get() = when {
            failed > 0 && queried == 0 -> "分类加载失败"
            failed > 0 -> "已完成的请求未返回作品"
            queried > 0 -> "支持此分类的目录首页未返回作品"
            unsupported > 0 -> "当前可用目录不支持此分类"
            else -> "当前没有可用的在线目录"
        }
}

internal class ManyuCategorySearch(
    private val enabledSources: GetEnabledSources,
    private val getRemoteManga: GetRemoteManga,
    private val sourceManager: SourceManager,
) {
    private val permits = Semaphore(4)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun browse(category: ManyuCategory) = enabledSources.subscribe()
        .map { sources -> sources.filterNot { it.isUsedLast || it.isStub || it.isLocal() } }
        .distinctUntilChangedBy { sources -> sources.map { it.id }.toSet() }
        .transformLatest { sources ->
            if (sources.isEmpty()) {
                emit(ManyuCategoryResults(loading = false))
                return@transformLatest
            }
            emit(ManyuCategoryResults(loading = true))
            val channel = Channel<Pair<Int, Result>>(Channel.UNLIMITED)
            coroutineScope {
                sources.forEachIndexed { index, source ->
                    launch {
                        val res = permits.withPermit { query(source, category) }
                        channel.send(index to res)
                    }
                }
                val collected = arrayOfNulls<Result>(sources.size)
                var completed = 0
                var queried = 0
                var unsupported = 0
                var failed = 0
                var lastWorks = emptyList<ManyuWork>()

                while (completed < sources.size) {
                    val (idx, res) = channel.receive()
                    collected[idx] = res
                    completed++
                    var hasNewItems = false
                    when (res) {
                        is Result.Page -> {
                            queried++
                            hasNewItems = res.variants.isNotEmpty()
                        }
                        Result.Unsupported -> unsupported++
                        Result.Failed -> failed++
                    }
                    val done = completed == sources.size
                    if (hasNewItems || done) {
                        val variants = collected.asSequence()
                            .filterIsInstance<Result.Page>()
                            .flatMap { it.variants.asSequence() }
                            .toList()
                        lastWorks = withContext(Dispatchers.Default) { groupWorks(variants) }
                        emit(
                            ManyuCategoryResults(
                                loading = !done,
                                works = lastWorks,
                                queried = queried,
                                unsupported = unsupported,
                                failed = failed,
                            ),
                        )
                    }
                }
            }
        }.catch { emit(ManyuCategoryResults(loading = false, failed = 1)) }

    private suspend fun query(source: Source, category: ManyuCategory): Result = try {
        withTimeoutOrNull(12_000) {
            val filters = withContext(Dispatchers.IO) { sourceManager.get(source.id)?.getFilterList() }
                ?: return@withTimeoutOrNull Result.Failed
            if (!filters.selectCategory(category)) return@withTimeoutOrNull Result.Unsupported
            when (val page = getRemoteManga(source.id, "", filters).load(
                PagingSource.LoadParams.Refresh(key = null, loadSize = 24, placeholdersEnabled = false),
            )) {
                is PagingSource.LoadResult.Page -> Result.Page(
                    page.data.map { WorkVariant(source.id, source.name, source.lang, it) },
                )
                is PagingSource.LoadResult.Error ->
                    if (page.throwable is NoResultsException) Result.Page(emptyList()) else Result.Failed
                is PagingSource.LoadResult.Invalid -> Result.Failed
            }
        } ?: Result.Failed
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Result.Failed
    } catch (_: LinkageError) {
        Result.Failed
    }

    private sealed interface Result {
        data class Page(val variants: List<WorkVariant>) : Result
        data object Unsupported : Result
        data object Failed : Result
    }
}
