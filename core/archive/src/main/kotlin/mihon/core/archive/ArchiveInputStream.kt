package mihon.core.archive

import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import mihon.core.archive.ArchiveEntry as MihonArchiveEntry

internal class ArchiveInputStream(buffer: Long, size: Long, private val onClose: () -> Unit) : InputStream() {
    private val lock = Any()

    private var isClosed = false

    private val oneByteBuffer = ByteBuffer.allocateDirect(1)
    private val archive = Archive.readNew()

    init {
        try {
            Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            Archive.readOpenMemoryUnsafe(archive, buffer, size)
        } catch (e: Throwable) {
            try {
                Archive.readFree(archive)
            } catch (cleanupError: Throwable) {
                e.addSuppressed(cleanupError)
            }
            throw e
        }
    }

    override fun read(): Int = synchronized(lock) {
        oneByteBuffer.clear()
        if (readData(oneByteBuffer) == -1) -1 else oneByteBuffer.get(0).toUByte().toInt()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        return synchronized(lock) { readData(ByteBuffer.wrap(b, off, len)) }
    }

    private fun readData(buffer: ByteBuffer): Int {
        checkOpen()
        val position = buffer.position()
        Archive.readData(archive, buffer)
        val count = buffer.position() - position
        return if (count == 0) -1 else count
    }

    override fun close() {
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            try {
                Archive.readFree(archive)
            } finally {
                onClose()
            }
        }
    }

    fun getNextEntry(): MihonArchiveEntry? = synchronized(lock) {
        checkOpen()
        Archive.readNextHeader(archive).takeUnless { it == 0L }?.let { entry ->
            val name = ArchiveEntry.pathnameUtf8(entry) ?: ArchiveEntry.pathname(entry)?.decodeToString() ?: return null
            val isFile = ArchiveEntry.filetype(entry) == ArchiveEntry.AE_IFREG
            MihonArchiveEntry(name, isFile)
        }
    }

    private fun checkOpen() {
        if (isClosed) throw IOException("Archive stream is closed")
    }
}
