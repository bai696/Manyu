package eu.kanade.tachiyomi.data.translation

import android.content.SharedPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class VisionCacheGateTest {

    @Test
    fun `clear before commit rejects stale cache file and selection mapping while preserving manual files`(
        @TempDir tempDir: File,
    ) {
        val gate = VisionCacheGate()
        val durableDir = File(tempDir, "manyu-gpt-pages").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val manualGlossary = File(durableDir, "manga-profile-101.json").apply { writeText("""{"terms":[]}""") }
        val prefs = InMemorySharedPreferences()

        val startEpoch = gate.captureEpoch()

        // Cache clear runs while translation is in-flight outside the lock
        VisionPage.clearTranslationCache(durableDir, cacheDir, prefs, mangaId = 101L, gate = gate)

        val fileName = "vision-names-v1-101-r1-fictionalhash01.json"
        val slotKey = VisionPage.slotKey(101L, 1L, 0)
        val committed = VisionPage.commitTranslationCache(
            expectedEpoch = startEpoch,
            durableDir = durableDir,
            sourceFile = File(durableDir, fileName),
            cacheFileName = fileName,
            payloadBytes = """{"hash":"fictionalhash01","groups":[]}""".toByteArray(),
            cached = false,
            partial = false,
            prefs = prefs,
            slotKey = slotKey,
            automatic = false,
            layerOriginal = false,
            gate = gate,
            writeFile = ::writePlain,
            copyFile = ::copyPlain,
        )

        assertFalse(committed)
        assertFalse(File(durableDir, fileName).exists())
        assertNull(prefs.getString(slotKey, null))
        assertTrue(manualGlossary.isFile)
    }

    @Test
    fun `clear blocks deterministically until in-flight commit exits gate then removes written file and selection`(
        @TempDir tempDir: File,
    ) {
        val gate = VisionCacheGate()
        val durableDir = File(tempDir, "manyu-gpt-pages").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val manualMemory = File(durableDir, "character-memory-202.json").apply { writeText("""{"names":[]}""") }
        val prefs = InMemorySharedPreferences()
        val startEpoch = gate.captureEpoch()

        val insideCommit = CountDownLatch(1)
        val allowCommitFinish = CountDownLatch(1)
        val clearStarted = CountDownLatch(1)
        val clearDone = CountDownLatch(1)

        val fileName = "vision-names-v1-202-r1-fictionalhash02.json"
        val slotKey = VisionPage.slotKey(202L, 5L, 2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val commitFuture = executor.submit<Boolean> {
                VisionPage.commitTranslationCache(
                    expectedEpoch = startEpoch,
                    durableDir = durableDir,
                    sourceFile = File(durableDir, fileName),
                    cacheFileName = fileName,
                    payloadBytes = """{"hash":"fictionalhash02","groups":[]}""".toByteArray(),
                    cached = false,
                    partial = false,
                    prefs = prefs,
                    slotKey = slotKey,
                    automatic = false,
                    layerOriginal = false,
                    gate = gate,
                    writeFile = { target, bytes ->
                        writePlain(target, bytes)
                        insideCommit.countDown()
                        assertTrue(allowCommitFinish.await(5, TimeUnit.SECONDS))
                    },
                    copyFile = ::copyPlain,
                )
            }

            assertTrue(insideCommit.await(5, TimeUnit.SECONDS))

            val clearFuture = executor.submit<Int> {
                clearStarted.countDown()
                val removed = VisionPage.clearTranslationCache(
                    durableDir = durableDir,
                    cacheDir = cacheDir,
                    prefs = prefs,
                    mangaId = 202L,
                    gate = gate,
                )
                clearDone.countDown()
                removed
            }

            assertTrue(clearStarted.await(5, TimeUnit.SECONDS))
            // Clear must NOT complete while commit holds the gate
            assertFalse(clearDone.await(150, TimeUnit.MILLISECONDS))

            allowCommitFinish.countDown()
            val committed = commitFuture.get(5, TimeUnit.SECONDS)
            val removed = clearFuture.get(5, TimeUnit.SECONDS)

            assertTrue(committed)
            assertEquals(1, removed)
            // After clear finishes, neither cache file nor selection mapping may remain
            assertFalse(File(durableDir, fileName).exists())
            assertNull(prefs.getString(slotKey, null))
            assertFalse(gate.isCurrent(startEpoch))
            assertTrue(manualMemory.isFile)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `writer capturing epoch mid-clear cannot resurrect deleted cache and lock-free check never blocks`() {
        val gate = VisionCacheGate()
        val beforeClearEpoch = gate.captureEpoch()

        val insideClear = CountDownLatch(1)
        val allowClearFinish = CountDownLatch(1)
        val writerRan = AtomicBoolean(false)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val clearFuture = executor.submit {
                gate.clear {
                    insideClear.countDown()
                    assertTrue(allowClearFinish.await(5, TimeUnit.SECONDS))
                }
            }

            assertTrue(insideClear.await(5, TimeUnit.SECONDS))

            // Lock-free checks on main thread must complete immediately without blocking on clear
            val midClearEpoch = gate.captureEpoch()
            assertFalse(gate.isCurrent(beforeClearEpoch))
            assertTrue(midClearEpoch != beforeClearEpoch)

            // Start a commit using the mid-clear epoch; it waits for clear to finish and must be rejected
            val commitFuture = executor.submit<Boolean> {
                gate.commitIfCurrent(midClearEpoch) {
                    writerRan.set(true)
                }
            }

            allowClearFinish.countDown()
            clearFuture.get(5, TimeUnit.SECONDS)

            assertFalse(commitFuture.get(5, TimeUnit.SECONDS))
            assertFalse(writerRan.get())

            // A fresh writer starting after clear succeeds
            val postClearEpoch = gate.captureEpoch()
            assertTrue(gate.commitIfCurrent(postClearEpoch) { writerRan.set(true) })
            assertTrue(writerRan.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `clear still invalidates epoch and releases lock when cleanup action throws`() {
        val gate = VisionCacheGate()
        val startEpoch = gate.captureEpoch()

        assertThrows(IllegalStateException::class.java) {
            gate.clear {
                throw IllegalStateException("simulated io error")
            }
        }

        assertFalse(gate.isCurrent(startEpoch))
        assertFalse(gate.commitIfCurrent(startEpoch) {})
        val freshEpoch = gate.captureEpoch()
        assertTrue(gate.commitIfCurrent(freshEpoch) {})
    }

    @Test
    fun `partial commit writes nothing and automatic hidden page keeps original selection prefix`(
        @TempDir tempDir: File,
    ) {
        val gate = VisionCacheGate()
        val durableDir = File(tempDir, "manyu-gpt-pages").apply { mkdirs() }
        val prefs = InMemorySharedPreferences()
        val slotKey = VisionPage.slotKey(303L, 8L, 1)

        // 1. Partial result must not write cache file or selection mapping
        val partialName = "vision-v1-fictionalpartial.json"
        val partialCommitted = VisionPage.commitTranslationCache(
            expectedEpoch = gate.captureEpoch(),
            durableDir = durableDir,
            sourceFile = File(durableDir, partialName),
            cacheFileName = partialName,
            payloadBytes = """{"hash":"fictionalpartial","partial":true,"groups":[]}""".toByteArray(),
            cached = false,
            partial = true,
            prefs = prefs,
            slotKey = slotKey,
            automatic = false,
            layerOriginal = false,
            gate = gate,
            writeFile = ::writePlain,
            copyFile = ::copyPlain,
        )
        assertFalse(partialCommitted)
        assertFalse(File(durableDir, partialName).exists())
        assertNull(prefs.getString(slotKey, null))

        // 2. Automatic translation on a user-hidden ("original:") page writes cache file but preserves "original:" pref
        prefs.edit().putString(slotKey, "original:").apply()
        val hiddenName = "vision-v1-fictionalhidden.json"
        val hiddenCommitted = VisionPage.commitTranslationCache(
            expectedEpoch = gate.captureEpoch(),
            durableDir = durableDir,
            sourceFile = File(durableDir, hiddenName),
            cacheFileName = hiddenName,
            payloadBytes = """{"hash":"fictionalhidden","partial":false,"groups":[]}""".toByteArray(),
            cached = false,
            partial = false,
            prefs = prefs,
            slotKey = slotKey,
            automatic = true,
            layerOriginal = false,
            gate = gate,
            writeFile = ::writePlain,
            copyFile = ::copyPlain,
        )
        assertTrue(hiddenCommitted)
        assertTrue(File(durableDir, hiddenName).isFile)
        assertEquals("original:", prefs.getString(slotKey, null))
    }

    private fun writePlain(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
    }

    private fun copyPlain(src: File, dest: File) {
        dest.parentFile?.mkdirs()
        dest.writeBytes(src.readBytes())
    }

    private class InMemorySharedPreferences(
        private val data: MutableMap<String, Any?> = LinkedHashMap(),
    ) : SharedPreferences {
        @Synchronized
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        @Synchronized
        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue

        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue

        @Synchronized
        override fun contains(key: String): Boolean = data.containsKey(key)

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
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
                synchronized(this@InMemorySharedPreferences) {
                    if (clearAll) data.clear()
                    for (k in removals) data.remove(k)
                    data.putAll(pending)
                }
            }
        }
    }
}
