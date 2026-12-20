package com.absolutex.remote.offline

import com.absolutex.remote.core.RangeTransport
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Result of promoting an L2 sparse cache into a complete offline file. */
sealed interface SparsePromoteResult {
    /** The whole file is durable on disk at [file] and ready to open. */
    data class Complete(
        val file: File,
        val sizeBytes: Long,
        val bytesReusedFromCache: Long,
        val bytesFetched: Long,
        val fellBackToFullCopy: Boolean,
    ) : SparsePromoteResult

    /** The caller cancelled before all blocks landed. */
    data class Cancelled(
        val copiedBytes: Long,
        val totalBytes: Long,
        val bytesReusedFromCache: Long,
        val bytesFetched: Long,
    ) : SparsePromoteResult
}

/**
 * Pure-Kotlin CRC32C (Castagnoli, polynomial 0x82F63B78) matching `absx-cache::crc32c`
 * and `com.absolutex.core.vfs.Crc32c`.
 */
internal object SparseCrc32c {
    private val table = IntArray(256).apply {
        for (i in 0 until 256) {
            var crc = i
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x82F63B78.toInt() else crc ushr 1
            }
            this[i] = crc
        }
    }

    fun update(initial: Int, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var crc = initial.inv()
        val end = offset + length
        for (i in offset until end) {
            val idx = (crc xor (bytes[i].toInt() and 0xFF)) and 0xFF
            crc = (crc ushr 8) xor table[idx]
        }
        return crc.inv()
    }
}

/**
 * Read/write codec compatible with `absx-cache::bitset` and `com.absolutex.core.vfs.SparseBitsFormat`.
 *
 * Binary layout (little-endian):
 * - bytes `0..7`:  magic `"ABSXBITS"`
 * - bytes `8..11`: version (`1`)
 * - bytes `12..15`: `block_size` (`> 0`)
 * - bytes `16..23`: `file_size` (`>= 0`)
 * - bytes `24..27`: `bitmap_len` (`== ceil(ceil(file_size / block_size) / 8)`)
 * - bytes `28..31`: `CRC32C` over header bytes `[0, 28)` followed by bitmap bytes `[32, 32 + bitmap_len)`
 * - bytes `32..`:   ready-block bitmap (LSB-first per byte)
 */
internal object SparseBitsCodec {
    private val MAGIC = byteArrayOf(
        'A'.code.toByte(), 'B'.code.toByte(), 'S'.code.toByte(), 'X'.code.toByte(),
        'B'.code.toByte(), 'I'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte(),
    )
    const val VERSION = 1
    const val HEADER_LEN = 32

    data class Decoded(val blockSize: Int, val fileSize: Long, val bitmap: ByteArray)

    fun blockCount(fileSize: Long, blockSize: Int): Int {
        if (fileSize <= 0L || blockSize <= 0) return 0
        val bs = blockSize.toLong()
        return ((fileSize + bs - 1L) / bs).toInt()
    }

    fun bitmapByteLen(numBlocks: Int): Int = (numBlocks + 7) / 8

    fun isBitSet(bitmap: ByteArray, blockIdx: Int): Boolean {
        val byteIdx = blockIdx ushr 3
        if (byteIdx !in bitmap.indices) return false
        return (bitmap[byteIdx].toInt() and (1 shl (blockIdx and 7))) != 0
    }

    fun setBit(bitmap: ByteArray, blockIdx: Int) {
        val byteIdx = blockIdx ushr 3
        if (byteIdx !in bitmap.indices) return
        bitmap[byteIdx] = (bitmap[byteIdx].toInt() or (1 shl (blockIdx and 7))).toByte()
    }

    fun encode(blockSize: Int, fileSize: Long, bitmap: ByteArray): ByteArray {
        val out = ByteArray(HEADER_LEN + bitmap.size)
        MAGIC.copyInto(out, 0)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(8, VERSION)
        buf.putInt(12, blockSize)
        buf.putLong(16, fileSize)
        buf.putInt(24, bitmap.size)
        val headerCrc = SparseCrc32c.update(0, out, 0, 28)
        val fullCrc = SparseCrc32c.update(headerCrc, bitmap, 0, bitmap.size)
        buf.putInt(28, fullCrc)
        bitmap.copyInto(out, HEADER_LEN)
        return out
    }

    fun decode(raw: ByteArray): Decoded? {
        if (raw.size < HEADER_LEN) return null
        for (i in MAGIC.indices) {
            if (raw[i] != MAGIC[i]) return null
        }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.getInt(8)
        if (version != VERSION) return null
        val blockSize = buf.getInt(12)
        if (blockSize <= 0) return null
        val fileSize = buf.getLong(16)
        if (fileSize < 0L) return null
        val bitmapLen = buf.getInt(24)
        val storedCrc = buf.getInt(28)
        if (bitmapLen < 0 || raw.size != HEADER_LEN + bitmapLen) return null
        val headerCrc = SparseCrc32c.update(0, raw, 0, 28)
        val computedCrc = SparseCrc32c.update(headerCrc, raw, HEADER_LEN, bitmapLen)
        if (storedCrc != computedCrc) return null
        val expectedLen = bitmapByteLen(blockCount(fileSize, blockSize))
        if (bitmapLen != expectedLen) return null
        return Decoded(blockSize, fileSize, raw.copyOfRange(HEADER_LEN, raw.size))
    }

    fun loadChecked(bitsFile: File, expectedFileSize: Long): Decoded? {
        if (!bitsFile.isFile) return null
        val raw = runCatching { bitsFile.readBytes() }.getOrNull() ?: return null
        val decoded = decode(raw) ?: return null
        if (decoded.fileSize != expectedFileSize) return null
        return decoded
    }
}

/**
 * Promotes an L2 `.sparse` + `.bits` cache into a complete offline copy with zero duplicate
 * network traffic for blocks already marked ready in a verified `.bits` bitmap.
 *
 * **Fail-closed invariant:** a sparse file is never trusted unless `.bits` exists, passes the
 * `ABSXBITS` header + version + bitmap-length + CRC32C checks, reports `fileSize == source.sizeBytes()`,
 * and the `.sparse` file matches `source.sizeBytes()`. On any mismatch or corruption, this falls
 * back to a full safe download via [OfflineCopier] so `0x00` sparse holes can never be published.
 *
 * **Crash-safety invariant:** bytes are assembled into a sibling `.part` file, flushed with
 * `channel.force(true)`, verified against the expected total length, and atomically moved into
 * [destination] via `Files.move(..., ATOMIC_MOVE)`.
 */
class SparseOfflinePromoter(
    private val fallbackCopier: OfflineCopier = OfflineCopier(),
) {

    @Throws(IOException::class)
    fun promote(
        source: RangeTransport,
        destination: File,
        sparseFile: File? = null,
        bitsFile: File? = null,
        cancelled: () -> Boolean = { false },
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): SparsePromoteResult {
        val total = source.sizeBytes()
        if (destination.isFile && destination.length() == total) {
            return SparsePromoteResult.Complete(
                file = destination,
                sizeBytes = total,
                bytesReusedFromCache = 0L,
                bytesFetched = 0L,
                fellBackToFullCopy = false,
            )
        }

        val validated = validateCache(sparseFile, bitsFile, total)
        if (validated == null) {
            return fallbackFullCopy(source, destination, total, cancelled, onProgress)
        }

        destination.parentFile?.mkdirs()
        val part = partFile(destination, total)
        val (blockSize, _, bitmap) = validated
        val numBlocks = SparseBitsCodec.blockCount(total, blockSize)
        var reusedBytes = 0L
        var fetchedBytes = 0L

        try {
            FileChannel.open(sparseFile!!.toPath(), StandardOpenOption.READ).use { sparse ->
                RandomAccessFile(part, "rw").use { out ->
                    out.setLength(total)
                    onProgress(0L, total)
                    for (blockIdx in 0 until numBlocks) {
                        if (cancelled()) {
                            return SparsePromoteResult.Cancelled(
                                copiedBytes = reusedBytes + fetchedBytes,
                                totalBytes = total,
                                bytesReusedFromCache = reusedBytes,
                                bytesFetched = fetchedBytes,
                            )
                        }
                        val offset = blockIdx.toLong() * blockSize.toLong()
                        val len = minOf(blockSize.toLong(), total - offset).toInt()
                        val data = if (SparseBitsCodec.isBitSet(bitmap, blockIdx)) {
                            readExactFromChannel(sparse, offset, len).also {
                                reusedBytes += len.toLong()
                            }
                        } else {
                            val chunk = source.readAt(offset, len)
                            if (chunk.size != len) {
                                throw IOException("transport gave ${chunk.size} of $len bytes at $offset")
                            }
                            fetchedBytes += len.toLong()
                            chunk
                        }
                        out.seek(offset)
                        out.write(data)
                        onProgress(reusedBytes + fetchedBytes, total)
                    }
                    out.channel.force(true)
                }
            }
            if (part.length() != total) {
                throw IOException("promoted copy finished at ${part.length()} bytes, expected $total")
            }
            Files.move(part.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return SparsePromoteResult.Complete(
                file = destination,
                sizeBytes = total,
                bytesReusedFromCache = reusedBytes,
                bytesFetched = fetchedBytes,
                fellBackToFullCopy = false,
            )
        } catch (t: Throwable) {
            part.delete()
            throw t
        }
    }

    private fun validateCache(
        sparseFile: File?,
        bitsFile: File?,
        expectedSize: Long,
    ): SparseBitsCodec.Decoded? {
        if (sparseFile == null || bitsFile == null) return null
        if (!sparseFile.isFile || !bitsFile.isFile) return null
        if (sparseFile.length() != expectedSize) return null
        return SparseBitsCodec.loadChecked(bitsFile, expectedSize)
    }

    private fun fallbackFullCopy(
        source: RangeTransport,
        destination: File,
        total: Long,
        cancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
    ): SparsePromoteResult {
        return when (val res = fallbackCopier.copy(source, destination, cancelled, onProgress)) {
            is OfflineCopyResult.Complete -> SparsePromoteResult.Complete(
                file = res.file,
                sizeBytes = res.sizeBytes,
                bytesReusedFromCache = 0L,
                bytesFetched = res.sizeBytes,
                fellBackToFullCopy = true,
            )
            is OfflineCopyResult.Cancelled -> SparsePromoteResult.Cancelled(
                copiedBytes = res.copiedBytes,
                totalBytes = total,
                bytesReusedFromCache = 0L,
                bytesFetched = res.copiedBytes,
            )
        }
    }

    private fun readExactFromChannel(channel: FileChannel, offset: Long, length: Int): ByteArray {
        val buf = ByteBuffer.allocate(length)
        var pos = offset
        while (buf.hasRemaining()) {
            val read = channel.read(buf, pos)
            if (read < 0) {
                throw EOFException("short read from sparse cache: ${buf.position()} of $length bytes at $offset")
            }
            pos += read.toLong()
        }
        return buf.array()
    }

    private companion object {
        // ponytail: re-copies cached blocks into a sibling `.part` rather than mutating `.sparse`
        // in place so cancellation or crash never corrupts the L2 cache; upgrade to hard-link /
        // in-place completion only if mobile storage overhead becomes measurable on >1 GiB books.
        fun partFile(destination: File, total: Long): File =
            File(destination.parentFile, "${destination.name}.$total.promote.part")
    }
}
