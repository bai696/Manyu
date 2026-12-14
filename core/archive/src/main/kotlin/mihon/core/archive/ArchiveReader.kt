package mihon.core.archive

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

class ArchiveReader(pfd: ParcelFileDescriptor) : Closeable {
    private val size = pfd.statSize
    private val address = Os.mmap(0, size, OsConstants.PROT_READ, OsConstants.MAP_PRIVATE, pfd.fileDescriptor, 0)
    private val lock = Any()
    private var isClosed = false
    private var openStreams = 0

    fun <T> useEntries(block: (Sequence<ArchiveEntry>) -> T): T = openStream().use {
        block(generateSequence { it.getNextEntry() })
    }

    fun getInputStream(entryName: String): InputStream? {
        val archive = openStream()
        var entryFound = false
        try {
            while (true) {
                val entry = archive.getNextEntry() ?: break
                if (entry.name == entryName) {
                    entryFound = true
                    return archive
                }
            }
            return null
        } finally {
            if (!entryFound) archive.close()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            if (openStreams == 0) Os.munmap(address, size)
        }
    }

    private fun openStream(): ArchiveInputStream {
        synchronized(lock) {
            if (isClosed) throw IOException("Archive reader is closed")
            openStreams++
        }
        try {
            return ArchiveInputStream(address, size, ::releaseStream)
        } catch (e: Throwable) {
            try {
                releaseStream()
            } catch (cleanupError: Throwable) {
                e.addSuppressed(cleanupError)
            }
            throw e
        }
    }

    // A page stream can outlive its chapter reader during a chapter switch or cancellation.
    private fun releaseStream() {
        synchronized(lock) {
            openStreams--
            if (isClosed && openStreams == 0) Os.munmap(address, size)
        }
    }
}
