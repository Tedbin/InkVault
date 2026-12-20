package com.inkvault.remote.ftp

import com.inkvault.model.Page
import com.inkvault.remote.core.SeekableReader
import com.inkvault.remote.core.ZipDirectory
import com.inkvault.source.EntryFilter
import com.inkvault.source.NaturalOrder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Streams CBZ pages off FTP through the ZIP central directory: index first, entry bytes later.
 *
 * Opening costs two small index transfers (EOCD tail + central directory), never a whole-file
 * pull; each page then costs its own exact range. STORED entries stream byte-for-byte, DEFLATED
 * entries inflate from the exact compressed range. Anything that is not a readable ZIP fails
 * fast with [IOException] instead of downloading.
 */
class FtpZipSource private constructor(
    private val reader: SeekableReader,
    private val entries: List<ZipDirectory.Entry>,
    override val pages: List<Page>,
) : RemoteFtpSource {

    override fun openPage(index: Int): InputStream {
        val entry = entries.getOrNull(index) ?: throw IndexOutOfBoundsException(pageMessage(index))
        if (entry.compressedSize > ENTRY_MAX_BYTES || entry.uncompressedSize > ENTRY_MAX_BYTES) {
            throw IOException("entry too large: ${entry.name}")
        }
        val range = dataRange(entry)
        return decode(entry, reader.readAt(range.offset, range.length))
    }

    override fun openCover(): InputStream {
        val first = entries.firstOrNull() ?: throw IOException("empty archive has no cover")
        // Covers render at thumbnail scale; a giant first entry is treated as hostile, not art.
        if (first.uncompressedSize > COVER_MAX_BYTES) throw IOException("cover too large: ${first.name}")
        return openPage(0)
    }

    /** Owns no connection — the transport outlives each source. */
    override fun close() = Unit

    private fun dataRange(entry: ZipDirectory.Entry): DataRange {
        if (entry.method != METHOD_STORED && entry.method != METHOD_DEFLATED) {
            throw IOException("unsupported ZIP method ${entry.method}: ${entry.name}")
        }
        // Sizes come from the central directory; the local header only locates the data start,
        // because entries written with a data descriptor leave zeroes in the local sizes.
        val start = ZipDirectory.localDataOffsetOf(reader::readAt, entry)
        return DataRange(start, entry.compressedSize.toInt())
    }

    private fun decode(entry: ZipDirectory.Entry, raw: ByteArray): InputStream {
        if (entry.method == METHOD_STORED) return ByteArrayInputStream(raw)
        val out = ByteArray(entry.uncompressedSize.toInt())
        // Inflater(true): ZIP stores raw RFC1951 deflate with no zlib header; the default fails.
        val inflater = Inflater(true)
        inflater.setInput(raw)
        try {
            var done = 0
            while (done < out.size && !inflater.finished()) {
                val count = inflater.inflate(out, done, out.size - done)
                if (count == EMPTY_INFLATE) break
                done += count
            }
            checkInflated(entry, done, out, inflater)
            return ByteArrayInputStream(out)
        } catch (expected: DataFormatException) {
            throw IOException("deflate error: ${entry.name}", expected)
        } finally {
            inflater.end()
        }
    }

    /**
     * A short stream and a long stream fail differently: too few bytes is a mismatch,
     * while a full buffer with the inflater unfinished is a truncation that would
     * otherwise serve a prefix silently.
     */
    private fun checkInflated(entry: ZipDirectory.Entry, done: Int, out: ByteArray, inflater: Inflater) {
        if (done != out.size) throw IOException("deflate size mismatch: ${entry.name}")
        if (out.isNotEmpty() && !inflater.finished()) {
            throw IOException("deflate stream longer than declared: ${entry.name}")
        }
    }

    private fun pageMessage(index: Int): String = "page $index of ${pages.size}"

    private data class DataRange(val offset: Long, val length: Int)

    companion object {
        /** Largest single entry materialised; hostile archives love 4 GiB size fields. */
        const val ENTRY_MAX_BYTES = 33_554_432L

        /** Covers render small; a bigger first entry is treated as hostile, not fetched. */
        const val COVER_MAX_BYTES = 12_582_912L
        private const val METHOD_STORED = 0
        private const val METHOD_DEFLATED = 8

        /**
         * Opens [path] for streaming: index transfers only, no whole-file pull. Reuses
         * [EntryFilter] and [NaturalOrder] from `:source:api` so remote pages match local ones.
         */
        @Throws(IOException::class)
        fun open(transport: FtpTransport, path: String): FtpZipSource {
            val size = transport.sizeBytes(path)
            val reader = SeekableReader(transport.bind(path), size)
            val kept = try {
                ZipDirectory.open(reader::readAt, size)
            } catch (e: ZipDirectory.EocdNotFoundException) {
                // Fail fast: without an index the only fallback is pulling the whole file.
                throw IOException("not a ZIP archive (TODO(remote-ftp): cached fallback)", e)
            }
            val filtered = kept
                .filter { EntryFilter.isPage(it.name) }
                // Stable sort: entries with identical names keep their archive order.
                .sortedWith(compareBy(NaturalOrder) { it.name })
            val pages = filtered.mapIndexed { index, entry ->
                Page(index = index, entryName = entry.name, sizeBytes = entry.uncompressedSize)
            }
            return FtpZipSource(reader, filtered, pages)
        }

        private const val EMPTY_INFLATE = 0
    }
}
