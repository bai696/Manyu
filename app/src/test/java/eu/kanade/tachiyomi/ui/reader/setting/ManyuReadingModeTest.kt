package eu.kanade.tachiyomi.ui.reader.setting

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class ManyuReadingModeTest {
    @Test
    fun `unset global mode is continuous webtoon without writing a preference`() {
        val mode = ReaderPreferences(InMemoryPreferenceStore()).defaultReadingMode
        mode.isSet() shouldBe false
        mode.get() shouldBe ReadingMode.WEBTOON.flagValue
        resolveReadingMode(ReadingMode.DEFAULT.flagValue, mode.get(), resolveDefault = true) shouldBe mode.get()
    }

    @Test
    fun `explicit global and manga choices keep existing precedence`() {
        val storedValue = ReadingMode.RIGHT_TO_LEFT.flagValue
        val store = InMemoryPreferenceStore(
            sequenceOf(InMemoryPreferenceStore.InMemoryPreference("pref_default_reading_mode_key", storedValue, 0)),
        )
        val global = ReaderPreferences(store).defaultReadingMode.get()
        global shouldBe storedValue

        val unset = ReadingMode.DEFAULT.flagValue
        val manga = ReadingMode.VERTICAL.flagValue
        resolveReadingMode(unset, global, resolveDefault = true) shouldBe storedValue
        resolveReadingMode(manga, global, resolveDefault = true) shouldBe manga
        resolveReadingMode(unset, global, resolveDefault = false) shouldBe unset
    }
}
