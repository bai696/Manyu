package eu.kanade.tachiyomi.data.translation

import android.content.SharedPreferences
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.VisionLayer
import li.joye.manyu.overlay.DrawPlan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.chapter.model.Chapter
import java.io.File

class VisionPageChapterOriginalTest {

    @Test
    fun `prefix helpers normalize idempotently and never stack original prefix`() {
        assertEquals("original:", VisionPage.markOriginalValue(null))
        assertEquals("original:", VisionPage.markOriginalValue(""))
        assertEquals("original:vision-v1-a.json", VisionPage.markOriginalValue("vision-v1-a.json"))
        assertEquals("original:vision-v1-a.json", VisionPage.markOriginalValue("original:vision-v1-a.json"))
        assertEquals("original:vision-v1-a.json", VisionPage.markOriginalValue("original:original:vision-v1-a.json"))
        assertEquals("original:", VisionPage.markOriginalValue("original:"))
        assertEquals("original:", VisionPage.markOriginalValue("original:original:"))

        assertNull(VisionPage.resumeTranslationValue(null))
        assertNull(VisionPage.resumeTranslationValue(""))
        assertNull(VisionPage.resumeTranslationValue("original:"))
        assertNull(VisionPage.resumeTranslationValue("original:   "))
        assertNull(VisionPage.resumeTranslationValue("original:original:"))
        assertEquals("vision-v1-a.json", VisionPage.resumeTranslationValue("original:vision-v1-a.json"))
        assertEquals("vision-v1-a.json", VisionPage.resumeTranslationValue("vision-v1-a.json"))
        assertEquals("vision-v1-a.json", VisionPage.resumeTranslationValue("original:original:vision-v1-a.json"))
    }

    @Test
    fun `empty null or negative-index chapters do not crash and perform zero writes`() {
        val prefs = InMemorySharedPreferences(mutableMapOf("10:20:0" to "vision-v1-keep.json"))

        val unloadedChapter = ReaderChapter(Chapter.create().copy(id = 20, mangaId = 10))
        assertNull(unloadedChapter.pages)
        VisionPage.showOriginalChapter(prefs, unloadedChapter)
        VisionPage.resumeTranslationChapter(prefs, unloadedChapter)

        val emptyChapter = ReaderChapter(Chapter.create().copy(id = 20, mangaId = 10)).apply {
            state = ReaderChapter.State.Loaded(emptyList())
        }
        VisionPage.showOriginalChapter(prefs, emptyChapter)
        VisionPage.resumeTranslationChapter(prefs, emptyChapter)

        val invalidIndexPage = ReaderPage(index = -1).apply { chapter = unloadedChapter }
        val invalidIndexChapter = ReaderChapter(Chapter.create().copy(id = 20, mangaId = 10)).apply {
            state = ReaderChapter.State.Loaded(listOf(invalidIndexPage))
        }
        VisionPage.showOriginalChapter(prefs, invalidIndexChapter)
        VisionPage.resumeTranslationChapter(prefs, invalidIndexChapter)

        assertEquals(0, prefs.editCount)
        assertEquals(0, prefs.applyCount)
        assertEquals("vision-v1-keep.json", prefs.getString("10:20:0", null))
        assertFalse(invalidIndexPage.visionLayer.value.original)
        assertTrue(VisionPage.chapterOriginalUpdates(10, 20, emptyList(), emptyMap()).isEmpty())
        assertTrue(VisionPage.chapterResumeUpdates(10, 20, listOf(-1, -5), emptyMap()).isEmpty())
    }

    @Test
    fun `chapter toggle uses single batch edit, is idempotent, preserves filenames and removes blank keys`() {
        val samplePlan = DrawPlan(100, 200, emptyList(), emptyList(), emptyList())
        val chapter = ReaderChapter(Chapter.create().copy(id = 99, mangaId = 7))
        val p0 = ReaderPage(index = 0).apply {
            this.chapter = chapter
            visionLayer.value = VisionLayer(plan = samplePlan, original = false)
        }
        val p1 = ReaderPage(index = 1).apply {
            this.chapter = chapter
            // plan is null, simulating an unloaded/unrestored page with an existing cached filename
            visionLayer.value = VisionLayer(plan = null, original = false)
        }
        val p2 = ReaderPage(index = 2).apply {
            this.chapter = chapter
            visionLayer.value = VisionLayer(plan = null, original = false)
        }
        val p3 = ReaderPage(index = 3).apply {
            this.chapter = chapter
            visionLayer.value = VisionLayer(plan = null, original = true)
        }
        chapter.state = ReaderChapter.State.Loaded(listOf(p0, p1, p2, p3))

        val k0 = VisionPage.slotKey(7, 99, 0)
        val k1 = VisionPage.slotKey(7, 99, 1)
        val k2 = VisionPage.slotKey(7, 99, 2)
        val k3 = VisionPage.slotKey(7, 99, 3)
        val unrelatedKey = VisionPage.slotKey(7, 100, 0)

        val prefs = InMemorySharedPreferences(
            mutableMapOf(
                k0 to "vision-v1-p0.json",
                k1 to "vision-v1-p1.json",
                // k2 is absent (untranslated)
                k3 to "original:vision-v1-p3.json",
                unrelatedKey to "vision-v1-other.json",
            ),
        )

        // First switch to original
        VisionPage.showOriginalChapter(prefs, chapter)
        assertEquals(1, prefs.editCount)
        assertEquals(1, prefs.applyCount)
        assertEquals("original:vision-v1-p0.json", prefs.getString(k0, null))
        assertEquals("original:vision-v1-p1.json", prefs.getString(k1, null))
        assertEquals("original:", prefs.getString(k2, null))
        assertEquals("original:vision-v1-p3.json", prefs.getString(k3, null))
        assertEquals("vision-v1-other.json", prefs.getString(unrelatedKey, null))

        // VisionLayer updated and plan preserved
        assertEquals(VisionLayer(plan = samplePlan, original = true), p0.visionLayer.value)
        assertEquals(VisionLayer(plan = null, original = true), p1.visionLayer.value)
        assertEquals(VisionLayer(plan = null, original = true), p2.visionLayer.value)
        assertEquals(VisionLayer(plan = null, original = true), p3.visionLayer.value)

        // hidden() takes effect immediately (both via layer and via stored pref even on a fresh VisionLayer)
        for ((page, key) in listOf(p0 to k0, p1 to k1, p2 to k2, p3 to k3)) {
            assertTrue(VisionPage.isHidden(page.visionLayer.value, prefs.getString(key, null)))
            assertTrue(VisionPage.isHidden(VisionLayer(), prefs.getString(key, null)))
        }

        // Second switch to original is idempotent (no stacked "original:original:")
        VisionPage.showOriginalChapter(prefs, chapter)
        assertEquals(2, prefs.editCount)
        assertEquals(2, prefs.applyCount)
        assertEquals("original:vision-v1-p0.json", prefs.getString(k0, null))
        assertEquals("original:vision-v1-p1.json", prefs.getString(k1, null))
        assertEquals("original:", prefs.getString(k2, null))
        assertEquals("original:vision-v1-p3.json", prefs.getString(k3, null))

        // Switch back to translation
        VisionPage.resumeTranslationChapter(prefs, chapter)
        assertEquals(3, prefs.editCount)
        assertEquals(3, prefs.applyCount)
        assertEquals("vision-v1-p0.json", prefs.getString(k0, null))
        // p1 had plan == null, yet its cached filename must still be preserved for future restore()
        assertEquals("vision-v1-p1.json", prefs.getString(k1, null))
        // p2 had blank filename after stripping prefix, so key must be removed
        assertFalse(prefs.contains(k2))
        assertNull(prefs.getString(k2, null))
        assertEquals("vision-v1-p3.json", prefs.getString(k3, null))
        assertEquals("vision-v1-other.json", prefs.getString(unrelatedKey, null))

        assertEquals(VisionLayer(plan = samplePlan, original = false), p0.visionLayer.value)
        assertEquals(VisionLayer(plan = null, original = false), p1.visionLayer.value)
        assertEquals(VisionLayer(plan = null, original = false), p2.visionLayer.value)
        assertEquals(VisionLayer(plan = null, original = false), p3.visionLayer.value)
        for ((page, key) in listOf(p0 to k0, p1 to k1, p2 to k2, p3 to k3)) {
            assertFalse(VisionPage.isHidden(page.visionLayer.value, prefs.getString(key, null)))
        }

        // Second resume is idempotent
        VisionPage.resumeTranslationChapter(prefs, chapter)
        assertEquals(4, prefs.editCount)
        assertEquals(4, prefs.applyCount)
        assertEquals("vision-v1-p0.json", prefs.getString(k0, null))
        assertEquals("vision-v1-p1.json", prefs.getString(k1, null))
        assertFalse(prefs.contains(k2))
        assertEquals("vision-v1-p3.json", prefs.getString(k3, null))
    }

    @Test
    fun `measure and clear translation cache supports per-manga and global cleanup while preserving memory files`(
        @TempDir tempDir: File,
    ) {
        val durableDir = File(tempDir, "manyu-gpt-pages").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val f1 = File(durableDir, "vision-v1-m1p0.json").apply { writeText("{\"groups\":[]}") }
        val f2 = File(durableDir, "vision-names-v1-10-r1-hash.json").apply { writeText("{\"groups\":[1,2]}") }
        val f3 = File(durableDir, "vision-v1-m2p0.json").apply { writeText("{\"groups\":[3]}") }
        val nonCache = File(durableDir, "character-memory-10.json").apply { writeText("{\"keep\":true}") }

        val prefs = InMemorySharedPreferences(
            mutableMapOf(
                VisionPage.slotKey(10, 1, 0) to f1.name,
                VisionPage.slotKey(10, 1, 1) to "original:${f2.name}",
                VisionPage.slotKey(20, 2, 0) to f3.name,
            ),
        )

        val before = VisionPage.measureTranslationCache(durableDir, cacheDir)
        assertEquals(3, before.pageFiles)
        assertEquals(f1.length() + f2.length() + f3.length(), before.totalBytes)

        // Per-manga cleanup removes manga 10 only and keeps manga 20 + non-cache files
        val removedManga10 = VisionPage.clearTranslationCache(durableDir, cacheDir, prefs, mangaId = 10L)
        assertEquals(2, removedManga10)
        assertFalse(f1.exists())
        assertFalse(f2.exists())
        assertTrue(f3.exists())
        assertTrue(nonCache.exists())
        assertNull(prefs.getString(VisionPage.slotKey(10, 1, 0), null))
        assertEquals(f3.name, prefs.getString(VisionPage.slotKey(20, 2, 0), null))

        // Global cleanup removes remaining vision page cache files, still keeping non-cache files
        val removedAll = VisionPage.clearTranslationCache(durableDir, cacheDir, prefs, mangaId = null)
        assertEquals(1, removedAll)
        assertFalse(f3.exists())
        assertTrue(nonCache.exists())
        assertEquals(0, VisionPage.measureTranslationCache(durableDir, cacheDir).pageFiles)
    }

    @Test
    fun `chapter toggle never creates modifies or deletes local cache json files`(@TempDir cacheDir: File) {
        val cacheFile = File(cacheDir, "vision-v1-deadbeef.json").apply {
            writeText("""{"hash":"deadbeef","groups":[]}""")
        }
        val originalContent = cacheFile.readText()
        val chapter = ReaderChapter(Chapter.create().copy(id = 5, mangaId = 3))
        val page = ReaderPage(index = 0).apply { this.chapter = chapter }
        chapter.state = ReaderChapter.State.Loaded(listOf(page))

        val key = VisionPage.slotKey(3, 5, 0)
        val prefs = InMemorySharedPreferences(mutableMapOf(key to cacheFile.name))

        VisionPage.showOriginalChapter(prefs, chapter)
        VisionPage.showOriginalChapter(prefs, chapter)
        VisionPage.resumeTranslationChapter(prefs, chapter)
        VisionPage.resumeTranslationChapter(prefs, chapter)

        assertTrue(cacheFile.isFile)
        assertEquals(originalContent, cacheFile.readText())
        assertEquals(listOf(cacheFile.name), cacheDir.listFiles()?.map { it.name })
    }

    private class InMemorySharedPreferences(
        private val data: MutableMap<String, Any?> = LinkedHashMap(),
    ) : SharedPreferences {
        var editCount = 0
            private set
        var applyCount = 0
            private set

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor {
            editCount++
            return object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removals = LinkedHashSet<String>()
                private var clearAll = false

                override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                    if (value == null) {
                        removals.add(key)
                        pending.remove(key)
                    } else {
                        removals.remove(key)
                        pending[key] = value
                    }
                }

                override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
                override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
                override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
                override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }

                override fun remove(key: String): SharedPreferences.Editor = apply {
                    removals.add(key)
                    pending.remove(key)
                }

                override fun clear(): SharedPreferences.Editor = apply {
                    clearAll = true
                    pending.clear()
                    removals.clear()
                }

                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    applyCount++
                    if (clearAll) data.clear()
                    for (k in removals) data.remove(k)
                    data.putAll(pending)
                }
            }
        }
    }
}
