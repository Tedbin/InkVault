package com.inkvault.remote.smb

import java.io.IOException

/**
 * In-memory [SmbTransport] recording every range. The test hook for the lane's core claim:
 * indexing + one page + cover must traffic a fraction of the file, never the whole thing.
 */
class FakeSmbTransport(private val files: Map<String, ByteArray>) : SmbTransport {
    data class Range(val path: String, val offset: Long, val length: Int)

    val ranges = ArrayList<Range>()

    /** Directory tree for listing tests: absent paths throw, like the missing share would. */
    var tree: Map<String, List<SmbEntry>> = emptyMap()

    val listed = ArrayList<String>()

    val bytesServed: Long get() = ranges.sumOf { it.length.toLong() }

    var closes = 0
        private set

    override fun sizeBytes(remotePath: String): Long =
        files[remotePath]?.size?.toLong() ?: throw IOException("no such file: $remotePath")

    override fun readAt(remotePath: String, offset: Long, length: Int): ByteArray {
        val bytes = files[remotePath] ?: throw IOException("no such file: $remotePath")
        if (offset + length > bytes.size) throw IOException("read past end")
        ranges.add(Range(remotePath, offset, length))
        return bytes.copyOfRange(offset.toInt(), (offset + length).toInt())
    }

    override fun close() {
        closes++
    }

    override fun listDir(remotePath: String): List<SmbEntry> {
        listed.add(remotePath)
        return tree[remotePath] ?: throw IOException("no such dir: $remotePath")
    }
}
