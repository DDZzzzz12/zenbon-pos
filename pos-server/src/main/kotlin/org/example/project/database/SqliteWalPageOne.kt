package org.example.project.database

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Reads page 1 of a SQLite database straight out of its `-wal` file, for a database whose main file is still zero
 * bytes (SQLite itself treats such a file as new and discards the WAL, so it cannot be asked). Only frames of the WAL's
 * own salt up to the last commit frame count; checksums are not verified, this is a look, not a recovery.
 */
object SqliteWalPageOne {
    private const val WAL_HEADER = 32
    private const val FRAME_HEADER = 24
    private const val USER_VERSION_OFFSET = 60
    private const val BTREE_HEADER_OFFSET = 100
    private const val CELL_COUNT_OFFSET = BTREE_HEADER_OFFSET + 3

    /** `(user_version, hasTables)` of the committed page 1 in [wal], or `null` when it holds none. */
    fun inspect(wal: File): Pair<Int, Boolean>? {
        RandomAccessFile(wal, "r").use { raf ->
            if (raf.length() < WAL_HEADER) return null
            val header = ByteArray(WAL_HEADER).also { raf.readFully(it) }
            val buffer = ByteBuffer.wrap(header)
            val pageSize = buffer.getInt(8).let { if (it == 1) 65536 else it }
            if (pageSize < 512) return null
            val salt1 = buffer.getInt(16)
            val salt2 = buffer.getInt(20)
            return committedPageOne(raf, pageSize, salt1, salt2)?.let { page ->
                val pageBuffer = ByteBuffer.wrap(page)
                pageBuffer.getInt(USER_VERSION_OFFSET) to ((pageBuffer.getShort(CELL_COUNT_OFFSET).toInt() and 0xFFFF) > 0)
            }
        }
    }

    private fun committedPageOne(
        raf: RandomAccessFile,
        pageSize: Int,
        salt1: Int,
        salt2: Int,
    ): ByteArray? {
        var committed: ByteArray? = null
        var pending: ByteArray? = null
        val frameHeader = ByteArray(FRAME_HEADER)
        var offset = WAL_HEADER.toLong()
        while (offset + FRAME_HEADER + pageSize <= raf.length()) {
            raf.seek(offset)
            raf.readFully(frameHeader)
            val fh = ByteBuffer.wrap(frameHeader)
            if (fh.getInt(8) != salt1 || fh.getInt(12) != salt2) break
            if (fh.getInt(0) == 1) pending = ByteArray(pageSize).also { raf.readFully(it) }
            if (fh.getInt(4) != 0 && pending != null) committed = pending
            offset += FRAME_HEADER + pageSize
        }
        return committed
    }
}
