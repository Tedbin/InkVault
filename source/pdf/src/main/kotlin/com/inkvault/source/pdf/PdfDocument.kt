package com.inkvault.source.pdf

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * A PDF opened through PDFium — backed either by a local [ParcelFileDescriptor] or by a
 * streaming [PdfBlockReader] (e.g. SMB/FTP/cloud over [SeekableReader] + [BlockCache]).
 */
@Suppress("TooManyFunctions")
class PdfDocument private constructor(
    private val backing: Closeable,
    private var handle: Long,
    override val pageCount: Int,
) : RenderedPageSource {

    private val lifecycle = ReentrantReadWriteLock()
    private val pageSizeCache = ConcurrentHashMap<Int, PdfPageSize>()
    private var closed = false

    private inline fun <T> withHandle(block: (Long) -> T): T = lifecycle.read {
        if (closed) throw IllegalStateException("PdfDocument is closed")
        block(handle)
    }

    override fun pageSize(pageIndex: Int): PdfPageSize {
        requirePageInRange(pageIndex)
        pageSizeCache[pageIndex]?.let { return it }
        val out = FloatArray(2)
        val ok = withHandle { Pdfium.nativePageSize(it, pageIndex, out) }
        if (!ok) {
            Log.e(TAG, "pageSize failed page=$pageIndex/$pageCount")
            throw IOException("unreadable page $pageIndex")
        }
        return PdfPageSize(out[0], out[1]).also { pageSizeCache[pageIndex] = it }
    }

    override fun renderTile(pageIndex: Int, tile: Rect, scale: Float, flags: Int): Bitmap =
        renderTile(pageIndex, tile, scale, flags, preemptible = false)

    override fun renderTile(
        pageIndex: Int,
        tile: Rect,
        scale: Float,
        flags: Int,
        preemptible: Boolean,
    ): Bitmap {
        PdfTiling.requireUsableTile(tile.left, tile.top, tile.right, tile.bottom)
        val bitmap = Bitmap.createBitmap(tile.width(), tile.height(), Bitmap.Config.ARGB_8888)
        renderTileInto(pageIndex, tile, scale, bitmap, flags, preemptible)
        return bitmap
    }

    fun renderTileInto(
        pageIndex: Int,
        tile: Rect,
        scale: Float,
        bitmap: Bitmap,
        flags: Int = 0,
        preemptible: Boolean = false,
    ) {
        requirePageInRange(pageIndex)
        PdfTiling.requireUsableTile(tile.left, tile.top, tile.right, tile.bottom)
        require(bitmap.isMutable) { "tile bitmap must be mutable" }
        require(bitmap.config == Bitmap.Config.ARGB_8888) {
            "tile bitmap must be ARGB_8888, was ${bitmap.config}"
        }
        require(bitmap.width == tile.width() && bitmap.height == tile.height()) {
            "tile bitmap is ${bitmap.width}x${bitmap.height}, tile is ${tile.width()}x${tile.height()}"
        }

        val size = pageSize(pageIndex)
        val scaledWidth = PdfTiling.scaledLength(size.width, scale)
        val scaledHeight = PdfTiling.scaledLength(size.height, scale)

        val ok = withHandle {
            Pdfium.nativeRenderTile(
                it,
                pageIndex,
                tile.left,
                tile.top,
                scaledWidth,
                scaledHeight,
                flags,
                preemptible,
                bitmap,
            )
        }
        if (!ok) {
            if (!preemptible) {
                Log.e(
                    TAG,
                    "renderTile failed page=$pageIndex/$pageCount tile=$tile scale=$scale " +
                        "scaled=${scaledWidth}x$scaledHeight flags=$flags",
                )
            }
            throw IOException("failed to render page $pageIndex tile $tile at scale $scale")
        }
    }

    override fun extractSingleJpeg(pageIndex: Int): PdfFastJpeg? {
        requirePageInRange(pageIndex)
        val transform = IntArray(TRANSFORM_OUT_LEN)
        val bytes = withHandle { Pdfium.nativeExtractSingleJpeg(it, pageIndex, transform) }
        return if (bytes != null && transform[1] == 0 && transform[2] == 0) {
            PdfFastJpeg(bytes = bytes, rotationDegrees = transform[0])
        } else {
            null
        }
    }

    override fun prefetchPage(pageIndex: Int) {
        prefetchPageAvailable(pageIndex)
    }

    override fun prefetchPageAvailable(pageIndex: Int): Boolean {
        if (pageIndex !in 0 until pageCount) return false
        return runCatching {
            withHandle { Pdfium.nativePrefetchPage(it, pageIndex) }
        }.getOrDefault(false)
    }

    @Suppress("UNCHECKED_CAST")
    override fun outline(): List<PdfOutlineEntry> {
        val raw = withHandle { Pdfium.nativeOutline(it) } ?: return emptyList()
        val titles = raw[0] as Array<String>
        val depths = raw[1] as IntArray
        val pages = raw[2] as IntArray
        return List(titles.size) { i ->
            PdfOutlineEntry(title = titles[i], depth = depths[i], pageIndex = pages[i])
        }
    }

    override fun cancelPending() {
        lifecycle.read {
            if (!closed && handle != 0L) {
                Pdfium.nativeCancel(handle)
            }
        }
    }

    override fun close() = lifecycle.write {
        if (!closed) {
            closed = true
            Pdfium.nativeClose(handle)
            handle = 0L
            runCatching { backing.close() }
        }
    }

    private fun requirePageInRange(pageIndex: Int) {
        if (pageIndex !in 0 until pageCount) {
            throw IndexOutOfBoundsException("page $pageIndex of $pageCount")
        }
    }

    companion object {
        private const val TAG = "PdfDocument"
        private const val TRANSFORM_OUT_LEN = 3

        /**
         * Opens a local PDF from a [ParcelFileDescriptor].
         */
        fun open(pfd: ParcelFileDescriptor, password: String? = null): PdfDocument {
            val error = IntArray(1)
            val handle = Pdfium.nativeOpen(pfd.fd, password?.toByteArray(Charsets.UTF_8), error)
            return finishOpen(handle, error[0], pfd)
        }

        /**
         * Configures native PDFium's remote streaming block cache ceiling and background prefetch
         * coalescing chunk size. Safe to call on JVM unit tests where native libraries are absent.
         */
        fun configureRemoteCache(cacheMaxBytes: Long, prefetchChunkBytes: Int) {
            runCatching { Pdfium.nativeConfigureRemoteCache(cacheMaxBytes, prefetchChunkBytes) }
        }

        /**
         * Opens a streaming remote PDF backed by [reader] and owned [backing] resource
         * (e.g. `RemoteOpenResult.ReadyPdf`, closed when this [PdfDocument] closes).
         */
        fun open(
            reader: PdfBlockReader,
            sizeBytes: Long,
            backing: Closeable,
            password: String? = null,
        ): PdfDocument {
            val error = IntArray(1)
            val handle = Pdfium.nativeOpenCallback(
                reader = reader,
                fileLen = sizeBytes,
                password = password?.toByteArray(Charsets.UTF_8),
                errorOut = error,
            )
            return finishOpen(handle, error[0], backing)
        }

        private fun finishOpen(handle: Long, errorCode: Int, backing: Closeable): PdfDocument {
            if (handle == 0L) throw PdfException.forCode(errorCode)
            val count = Pdfium.nativePageCount(handle)
            if (count <= 0) {
                Pdfium.nativeClose(handle)
                throw PdfException(PdfException.ERR_FORMAT, "document declares no pages")
            }
            return PdfDocument(backing, handle, count)
        }
    }
}

/** A PDFium failure, carrying the FPDF_ERR_* code so callers can branch without string checks. */
open class PdfException(val code: Int, message: String) : IOException(message) {
    companion object {
        const val ERR_UNKNOWN = 1
        const val ERR_FILE = 2
        const val ERR_FORMAT = 3
        const val ERR_PASSWORD = 4
        const val ERR_SECURITY = 5
        const val ERR_PAGE = 6

        internal fun forCode(code: Int): PdfException = when (code) {
            ERR_PASSWORD -> PdfPasswordException()
            ERR_FILE -> PdfException(code, "file could not be opened")
            ERR_FORMAT -> PdfException(code, "not a PDF, or corrupted")
            ERR_SECURITY -> PdfException(code, "unsupported security scheme")
            ERR_PAGE -> PdfException(code, "page not found or content error")
            else -> PdfException(ERR_UNKNOWN, "unknown PDFium error ($code)")
        }
    }
}

/** Encrypted document: either no password was supplied, or the one supplied was wrong. */
class PdfPasswordException : PdfException(ERR_PASSWORD, "password required or incorrect")
