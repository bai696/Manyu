package eu.kanade.tachiyomi.ui.home

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ManyuCategorySearchTest {
    @Test
    fun `selects only the explicit origin option`() {
        val language = Select("Language", "All", "Chinese")
        val origin = Select("漫畫地區", "全部", "日本", "中國漫畫")
        assertTrue(FilterList(language, origin).selectCategory(ManyuCategory.Chinese))
        assertEquals(0, language.state)
        assertEquals(2, origin.state)
    }

    @Test
    fun `language and partial matches cannot stand in for origin`() {
        val language = Select("Language", "All", "Chinese")
        val genre = Select("Genre", "All", "Chinese", "Manhua-inspired")
        assertFalse(FilterList(language, genre).selectCategory(ManyuCategory.Chinese))
        assertEquals(0, language.state)
        assertEquals(0, genre.state)
    }

    @Test
    fun `includes an exact genre option in a native group`() {
        val unrelated = object : Filter.CheckBox("Live Action") {}
        val action = object : Filter.TriState("Action", Filter.TriState.STATE_EXCLUDE) {}
        val group = object : Filter.Group<Filter<*>>("Genres", listOf(unrelated, action)) {}
        assertTrue(FilterList(group).selectCategory(ManyuCategory.Action))
        assertFalse(unrelated.state)
        assertTrue(action.isIncluded())
    }

    @Test
    fun `status option must belong to a status filter`() {
        val genre = Select("Genre", "All", "Completed")
        val status = Select("連載狀態", "全部", "連載中", "已完結")
        assertTrue(FilterList(genre, status).selectCategory(ManyuCategory.Completed))
        assertEquals(0, genre.state)
        assertEquals(2, status.state)
    }

    @Test
    fun `unsupported failed and empty completion have distinct titles`() {
        assertEquals("当前可用目录不支持此分类", ManyuCategoryResults(unsupported = 2).emptyTitle)
        assertEquals("分类加载失败", ManyuCategoryResults(unsupported = 1, failed = 1).emptyTitle)
        assertEquals("支持此分类的目录首页未返回作品", ManyuCategoryResults(queried = 1).emptyTitle)
        assertEquals("已完成的请求未返回作品", ManyuCategoryResults(queried = 1, failed = 1).emptyTitle)
    }

    private class Select(name: String, vararg options: String) : Filter.Select<String>(name, arrayOf(*options))
}
