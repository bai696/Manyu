// SPDX-License-Identifier: GPL-3.0-only
package eu.kanade.tachiyomi.data.translation

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** The index is disposable. A miss is rebuilt from the source digest and cached page files. */
internal class ManyuRenderIndex(private val directory: File, private val index: File) {
    private val lock = Any()
    private val atomicIndex = AtomicFile(index)
    private val entries by lazy { load() }
    private var generation = 0L

    fun generation(): Long = synchronized(lock) { generation }

    fun lookup(key: String, revision: String): File? = synchronized(lock) {
        entries[key]?.takeIf { it.endsWith("-$revision.jpg") }?.let { name ->
            File(directory, name).takeIf(File::isCompleteJpeg)
        }
    }

    fun record(key: String, image: File, expectedGeneration: Long) {
        synchronized(lock) {
            if (expectedGeneration != generation || !image.isCompleteJpeg() || entries[key] == image.name) return
            entries[key] = image.name
            // An index failure leaves the complete image usable. A restart can rebuild the index.
            runCatching {
                index.writeAtomically { output ->
                    val writer = output.bufferedWriter()
                    for ((entryKey, name) in entries) {
                        writer.append(entryKey).append('\t').append(name).append('\n')
                    }
                    writer.flush()
                }
            }
        }
    }

    fun clear(): Boolean = synchronized(lock) {
        generation++
        entries.clear()
        atomicIndex.delete()
        directory.listFiles().orEmpty().map(File::delete).all { it }
    }

    fun commitIfCurrent(expectedGeneration: Long, commit: () -> Unit): Boolean = synchronized(lock) {
        if (expectedGeneration != generation) return false
        commit()
        true
    }

    private fun load(): MutableMap<String, String> = try {
        atomicIndex.openRead().bufferedReader().useLines { lines ->
            lines.mapNotNull { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size == 2 && KEY.matches(parts[0]) && FILE.matches(parts[1])) {
                    parts[0] to parts[1]
                } else {
                    null
                }
            }.toMap().toMutableMap()
        }
    } catch (_: FileNotFoundException) {
        mutableMapOf()
    } catch (_: IOException) {
        mutableMapOf()
    }

    companion object {
        private val KEY = Regex("[0-9a-f]{64}")
        private val FILE = Regex("[0-9a-f]{64}-[a-zA-Z0-9.-]+\\.jpg")
    }
}

internal fun File.isCompleteJpeg(): Boolean = try {
    java.io.RandomAccessFile(this, "r").use { file ->
        if (file.length() < 4L || file.readUnsignedShort() != 0xffd8) {
            false
        } else {
            file.seek(file.length() - 2)
            file.readUnsignedShort() == 0xffd9
        }
    }
} catch (_: IOException) {
    false
}
