package com.inkvault.remote.core

import com.inkvault.model.BookIdentity
import com.inkvault.model.ComicInfo
import com.inkvault.model.Page
import com.inkvault.source.ComicSource
import com.inkvault.source.EntryFilter
import com.inkvault.source.NaturalOrder
import com.inkvault.source.epub.EpubBook
import com.inkvault.source.epub.EpubPackage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * ZIP/CBZ over a core [SeekableReader], as a [ComicSource] the reader already knows.
 * [CoreComicSource.open] also recognises `%PDF-` headers and returns [RemoteOpenResult.ReadyPdf]
 * backed by a [SeekableReader] so PDFium can stream remote PDFs without downloading them whole.
 */
class CoreComicSource private constructor(
    private val transport: RangeTransport,
    private val reader: SeekableReader,
    private val entries: List<ZipDirectory.Entry>,
    override val pages: List<Page>,
    override val comicInfo: ComicInfo? = null,
    private val coverEntry: ZipDirectory.Entry? = null,
) : ComicSource {

    private val cacheLock = Any()

    @Volatile
    private var closed = false

    private val pageCache = LinkedHashMap<Int, ByteArray>(CACHE_SLOTS, LOAD_FACTOR, true)
    private var cachedBytes = 0L

    override fun openPage(index: Int): InputStream {
        val page = pages.getOrNull(index)
            ?: throw IndexOutOfBoundsException("page $index of ${pages.size}")
        synchronized(cacheLock) {
            pageCache[page.index]?.let { return ByteArrayInputStream(it) }
        }
        val data = fetchPage(entries[page.index])
        cachePage(page.index, data)
        return ByteArrayInputStream(data)
    }

    override fun openCover(): InputStream {
        val cover = coverEntry ?: run {
            if (pages.isEmpty()) throw IOException("archive has no pages")
            return openPage(0)
        }
        return ByteArrayInputStream(fetchPage(cover))
    }

    override fun close() {
        synchronized(cacheLock) {
            if (closed) return
            closed = true
            pageCache.clear()
            cachedBytes = 0L
        }
        runCatching { transport.close() }
    }

    private fun fetchPage(entry: ZipDirectory.Entry): ByteArray {
        checkEntrySizes(entry)
        ensureOpen()
        // Coalesce ZIP local file header + compressed payload into a single ranged read when
        // possible, cutting uncached remote page jumps from 2 serial SMB round trips to 1 (#24).
        val compLen = entry.compressedSize.toInt()
        val nameBytesEst = entry.name.toByteArray(Charsets.UTF_8).size
        val estimatedSpan = LOCAL_HEADER_FIXED + nameBytesEst + LOCAL_EXTRA_PREFETCH + compLen
        val available = reader.sizeBytes - entry.localHeaderOffset
        val data = if (available >= LOCAL_HEADER_FIXED && estimatedSpan <= available) {
            val combined = readChecked(entry.localHeaderOffset, estimatedSpan)
            ensureOpen()
            val dataRel = parseLocalDataRelOffset(combined, entry.name)
            if (dataRel + compLen <= combined.size) {
                combined.copyOfRange(dataRel, dataRel + compLen)
            } else {
                ensureOpen()
                reader.readAt(entry.localHeaderOffset + dataRel, compLen)
            }
        } else {
            val dataOffset = ZipDirectory.localDataOffsetOf(::readChecked, entry)
            ensureOpen()
            reader.readAt(dataOffset, compLen)
        }
        return if (entry.method == ZipDirectory.METHOD_STORED) {
            data
        } else {
            inflateEntry(data, entry)
        }
    }

    private fun parseLocalDataRelOffset(header: ByteArray, entryName: String): Int {
        if (header.size < LOCAL_HEADER_FIXED || ZipDirectory.s32(header, 0) != LOCAL_HEADER_SIG) {
            throw IOException("bad local header: $entryName")
        }
        return LOCAL_HEADER_FIXED +
            ZipDirectory.u16(header, LOCAL_NAME_LEN_OFF) +
            ZipDirectory.u16(header, LOCAL_EXTRA_LEN_OFF)
    }

    private fun cachePage(index: Int, data: ByteArray) {
        synchronized(cacheLock) {
            val previous = pageCache.put(index, data)
            cachedBytes += data.size.toLong() - (previous?.size ?: 0)
            val eldest = pageCache.entries.iterator()
            while (cachedBytes > MAX_CACHED_BYTES && eldest.hasNext()) {
                val victim = eldest.next()
                eldest.remove()
                cachedBytes -= victim.value.size.toLong()
            }
        }
    }

    private fun readChecked(offset: Long, length: Int): ByteArray {
        ensureOpen()
        return reader.readAt(offset, length)
    }

    private fun ensureOpen() {
        if (closed) throw IOException("remote book closed")
    }

    companion object {
        const val MAX_ENTRY_BYTES = 32L * 1024 * 1024
        const val MAX_DECOMPRESSED_BYTES = 64L * 1024 * 1024
        const val MAX_CACHED_BYTES = 8L * 1024 * 1024

        private const val MIN_MAGIC_SIZE = 4
        private const val PDF_MAGIC_SIZE = 5
        private const val ZIP_MAGIC_0 = 0x50
        private const val ZIP_MAGIC_1 = 0x4B
        private const val ZIP_MAGIC_2 = 0x03
        private const val ZIP_MAGIC_3 = 0x04
        private const val PDF_MAGIC_0 = 0x25 // '%'
        private const val PDF_MAGIC_1 = 0x50 // 'P'
        private const val PDF_MAGIC_2 = 0x44 // 'D'
        private const val PDF_MAGIC_3 = 0x46 // 'F'
        private const val PDF_MAGIC_4 = 0x2D // '-'
        private const val INFLATE_CHUNK_BYTES = 8 * 1024
        private const val INFLATE_START_BYTES = 64 * 1024L
        private const val CACHE_SLOTS = 8
        private const val LOCAL_HEADER_FIXED = 30
        private const val LOCAL_HEADER_SIG = 0x04034b50
        private const val LOCAL_NAME_LEN_OFF = 26
        private const val LOCAL_EXTRA_LEN_OFF = 28
        private const val LOCAL_EXTRA_PREFETCH = 64
        private const val LOAD_FACTOR = 0.75f

        private enum class SniffedFormat { ZIP, PDF, UNSUPPORTED }

        @Throws(IOException::class)
        fun open(
            transport: RangeTransport,
            displayName: String,
            prefetchHead: Boolean = false,
        ): RemoteOpenResult {
            var ready = false
            try {
                val size = transport.sizeBytes()
                if (size < MIN_MAGIC_SIZE) {
                    return RemoteOpenResult.DownloadRequired(
                        "file too small for an archive — download for offline",
                    )
                }
                val probeLen = minOf(size, PDF_MAGIC_SIZE.toLong()).toInt()
                val reader = SeekableReader(transport, size)
                // Cover extraction always reads page 0 immediately, so routing the magic sniff
                // through SeekableReader keeps block 0 resident and saves one remote RTT.
                val magic = if (prefetchHead) {
                    reader.readAt(0, probeLen)
                } else {
                    transport.readAt(0, probeLen)
                }
                when (sniffFormat(magic)) {
                    SniffedFormat.PDF -> {
                        ready = true
                        return RemoteOpenResult.ReadyPdf(
                            reader = reader,
                            transport = transport,
                            identity = BookIdentity.of(displayName, size),
                            displayName = displayName,
                            sizeBytes = size,
                        )
                    }
                    SniffedFormat.ZIP -> {
                        val allEntries = ZipDirectory.open(reader::readAt, size)
                        val isEpubName = displayName.endsWith(".epub", ignoreCase = true)
                        val hasContainerXml = allEntries.any { it.name.equals(EPUB_CONTAINER_XML, ignoreCase = true) }
                        if (isEpubName || hasContainerXml) {
                            val epubResult = openEpub(transport, reader, allEntries, displayName, size, isEpubName)
                            if (epubResult != null) {
                                ready = epubResult is RemoteOpenResult.Ready ||
                                    epubResult is RemoteOpenResult.ReadyTextEpub
                                return epubResult
                            }
                        }
                        val entries = allEntries
                            .filter { EntryFilter.isPage(it.name) }
                            .sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
                        val pages = entries.mapIndexed { index, entry ->
                            Page(index = index, entryName = entry.name, sizeBytes = entry.uncompressedSize)
                        }
                        val source = CoreComicSource(transport, reader, entries, pages)
                        ready = true
                        return RemoteOpenResult.Ready(
                            source,
                            BookIdentity.of(displayName, size),
                            displayName,
                            size,
                        )
                    }
                    SniffedFormat.UNSUPPORTED -> {
                        return RemoteOpenResult.DownloadRequired(
                            "remote streaming supports ZIP/CBZ and PDF only " +
                                "(CBR/CB7/CBT need a full-file index) — download for offline",
                        )
                    }
                }
            } finally {
                if (!ready) {
                    runCatching { transport.close() }
                }
            }
        }

        private fun sniffFormat(magic: ByteArray): SniffedFormat = when {
            isPdfMagic(magic) -> SniffedFormat.PDF
            isZipMagic(magic) -> SniffedFormat.ZIP
            else -> SniffedFormat.UNSUPPORTED
        }

        private fun isPdfMagic(magic: ByteArray): Boolean {
            if (magic.size < PDF_MAGIC_SIZE) return false
            return magic[0].toInt() and BYTE_MASK == PDF_MAGIC_0 &&
                magic[1].toInt() and BYTE_MASK == PDF_MAGIC_1 &&
                magic[BYTE_INDEX_2].toInt() and BYTE_MASK == PDF_MAGIC_2 &&
                magic[BYTE_INDEX_3].toInt() and BYTE_MASK == PDF_MAGIC_3 &&
                magic[BYTE_INDEX_4].toInt() and BYTE_MASK == PDF_MAGIC_4
        }

        private fun isZipMagic(magic: ByteArray): Boolean {
            if (magic.size < MIN_MAGIC_SIZE) return false
            val header = magic[0].toInt() and BYTE_MASK == ZIP_MAGIC_0 &&
                magic[1].toInt() and BYTE_MASK == ZIP_MAGIC_1
            val kind = magic[BYTE_INDEX_2].toInt() and BYTE_MASK == ZIP_MAGIC_2 &&
                magic[BYTE_INDEX_3].toInt() and BYTE_MASK == ZIP_MAGIC_3
            return header && kind
        }

        private fun checkEntrySizes(entry: ZipDirectory.Entry) {
            if (entry.compressedSize > MAX_ENTRY_BYTES) {
                throw IOException("entry too large: ${entry.compressedSize} bytes")
            }
            checkDeclaredSize(entry.uncompressedSize)
        }

        private fun checkDeclaredSize(declared: Long) {
            if (declared > MAX_DECOMPRESSED_BYTES) {
                throw IOException("entry too large when inflated: $declared bytes")
            }
        }

        private fun inflateEntry(data: ByteArray, entry: ZipDirectory.Entry): ByteArray {
            val declared = entry.uncompressedSize
            checkDeclaredSize(declared)
            if (data.isEmpty() && declared == 0L) return ByteArray(0)
            val inflater = Inflater(true)
            try {
                inflater.setInput(data)
                val out = ByteArrayOutputStream(minOf(declared, INFLATE_START_BYTES).toInt())
                val chunk = ByteArray(INFLATE_CHUNK_BYTES)
                var total = 0L
                while (!inflater.finished()) {
                    if (inflater.needsInput()) throw IOException("truncated deflated entry")
                    val count = inflateOnce(inflater, chunk, entry.name)
                    total += count
                    if (total > declared) throw IOException("decompressed output past declared size")
                    out.write(chunk, 0, count)
                }
                ensureExactSize(entry, total, declared)
                return out.toByteArray()
            } finally {
                inflater.end()
            }
        }

        private fun inflateOnce(inflater: Inflater, chunk: ByteArray, entryName: String): Int {
            try {
                return inflater.inflate(chunk)
            } catch (e: DataFormatException) {
                throw IOException("deflate error: $entryName", e)
            }
        }

        private fun ensureExactSize(entry: ZipDirectory.Entry, total: Long, declared: Long) {
            if (total < declared) throw IOException("decompressed output shorter than declared: ${entry.name}")
        }

        private const val BYTE_MASK = 0xFF
        private const val BYTE_INDEX_2 = 2
        private const val BYTE_INDEX_3 = 3
        private const val BYTE_INDEX_4 = 4
        private const val EPUB_CONTAINER_XML = "META-INF/container.xml"

        private fun openEpub(
            transport: RangeTransport,
            reader: SeekableReader,
            allEntries: List<ZipDirectory.Entry>,
            displayName: String,
            size: Long,
            isEpubName: Boolean,
        ): RemoteOpenResult? {
            val byLower = HashMap<String, ZipDirectory.Entry>(allEntries.size)
            for (entry in allEntries) {
                byLower.putIfAbsent(entry.name.lowercase(), entry)
            }
            val parsed = EpubPackage.parse(allEntries.map { it.name }) { name ->
                val entry = byLower[name.lowercase()] ?: return@parse null
                readSmallEntry(reader, entry)
            }
            val identity = BookIdentity.of(displayName, size)
            return when (parsed) {
                is EpubBook.Pages -> {
                    val pageEntries = parsed.entryNames.mapNotNull { byLower[it.lowercase()] }
                    val pages = pageEntries.mapIndexed { index, entry ->
                        Page(index = index, entryName = entry.name, sizeBytes = entry.uncompressedSize)
                    }
                    val coverEntry = parsed.coverEntryName?.let { byLower[it.lowercase()] }
                    val comicInfo = parsed.readingFlow?.let { ComicInfo(readingFlow = it) }
                    RemoteOpenResult.Ready(
                        source = CoreComicSource(transport, reader, pageEntries, pages, comicInfo, coverEntry),
                        identity = identity,
                        displayName = displayName,
                        sizeBytes = size,
                    )
                }
                is EpubBook.Reflowable -> RemoteOpenResult.ReadyTextEpub(
                    transport = transport,
                    identity = identity,
                    displayName = displayName,
                    sizeBytes = size,
                )
                EpubBook.Malformed -> if (isEpubName) {
                    RemoteOpenResult.DownloadRequired(
                        "malformed EPUB container — download for offline inspection",
                    )
                } else {
                    null
                }
            }
        }

        private fun readSmallEntry(reader: SeekableReader, entry: ZipDirectory.Entry): ByteArray? {
            if (entry.compressedSize > EpubPackage.MAX_XML_BYTES) return null
            if (entry.uncompressedSize > EpubPackage.MAX_XML_BYTES) return null
            val dataOffset = runCatching { ZipDirectory.localDataOffsetOf(reader::readAt, entry) }
                .getOrNull() ?: return null
            val raw = runCatching { reader.readAt(dataOffset, entry.compressedSize.toInt()) }
                .getOrNull() ?: return null
            return runCatching {
                if (entry.method == ZipDirectory.METHOD_STORED) raw else inflateEntry(raw, entry)
            }.getOrNull()
        }
    }
}
