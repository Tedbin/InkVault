package com.inkvault.source.pdf

import android.graphics.Bitmap
import android.graphics.Rect
import java.io.Closeable

/**
 * A container whose pages are *rendered on demand* rather than read out as encoded images.
 *
 * This is deliberately NOT `com.inkvault.source.ComicSource`. That interface hands the
 * caller an `InputStream` per page, which assumes the page already exists as a compressed
 * bitmap inside the container — true for cbz/cbr/cb7/cbt, false for PDF, where a page is a
 * display list with no fixed resolution and no byte range to hand out. Forcing PDF through
 * `openPage(): InputStream` would mean rasterising a whole page to PNG in memory just to
 * decode it straight back, at a resolution nothing has chosen yet.
 *
 * TODO(source-api): this interface belongs in :source:api next to ComicSource, as the
 * rendered-source counterpart, so the reader can hold either behind one type. Doing that
 * needs two things from files this lane does not own:
 *   1. A shared supertype in `source/api/ComicSource.kt` — something like
 *      `interface PageContainer : Closeable { val pageCount: Int }` that both
 *      `ComicSource` and this interface extend, so :feature:reader can accept either.
 *   2. `core/model/Types.kt`'s `Page` currently requires a non-null `entryName`, which a PDF
 *      page does not have. Either make `entryName` nullable, or add a
 *      `RenderedPage(index, widthPoints, heightPoints)` alongside it.
 * Until both land, :source:pdf keeps its own types and does not depend on :source:api.
 */
interface RenderedPageSource : Closeable {
    val pageCount: Int

    /** Intrinsic page size in PostScript points (1/72"). */
    fun pageSize(pageIndex: Int): PdfPageSize

    /**
     * Renders one tile of a page.
     *
     * [scale] is device pixels per point, so 1.0 is 72 dpi and the full page at that scale
     * measures [PdfPageSize.width] x [PdfPageSize.height] pixels. [tile] selects a region of
     * that scaled page; the returned bitmap is exactly [Rect.width] x [Rect.height] and is
     * always ARGB_8888. Regions extending past the page edge come back white rather than
     * clipped, so callers get a uniform tile grid.
     */
    fun renderTile(pageIndex: Int, tile: Rect, scale: Float, flags: Int = 0): Bitmap

    /**
     * Renders one tile with an optional [preemptible] priority hint.
     *
     * When [preemptible] is true (e.g. thumbnails or background tiles), PDFium renders
     * progressively via `IFSDK_PAUSE` and yields the global mutex whenever a high-priority
     * visible/zoom tile request is waiting.
     *
     * Declared as a separate 5-argument overload so existing [RenderedPageSource]
     * implementations overriding the 4-argument form remain source- and binary-compatible.
     */
    fun renderTile(
        pageIndex: Int,
        tile: Rect,
        scale: Float,
        flags: Int,
        preemptible: Boolean,
    ): Bitmap = renderTile(pageIndex, tile, scale, flags)

    /**
     * Hints that [pageIndex] will be needed soon so streaming backends (e.g. remote SMB PDFs)
     * can stage its blocks in the background without blocking visible renders (#49).
     */
    fun prefetchPage(pageIndex: Int) = Unit

    /**
     * Preemptibly stages [pageIndex] and returns true only when all page bytes are resident.
     * Returns false when yielded to a foreground render or cancelled so background prefetch
     * never falls through to a high-priority blocking load.
     */
    fun prefetchPageAvailable(pageIndex: Int): Boolean = true

    /**
     * Signals any in-flight native staging or rendering work to abort promptly so [close] can
     * release native heap without waiting on background SMB round-trips (#55, #57).
     */
    fun cancelPending() = Unit

    /**
     * Extracts raw compressed JPEG bytes when [pageIndex] consists solely of a single opaque
     * DCTDecode image covering the page bounds (#61). Returns null for any mixed/non-JPEG
     * page so callers fall back seamlessly to [renderTile].
     */
    fun extractSingleJpeg(pageIndex: Int): PdfFastJpeg? = null

    /** Empty when the document declares no outline. */
    fun outline(): List<PdfOutlineEntry>
}

/** Page dimensions in PostScript points. */
data class PdfPageSize(val width: Float, val height: Float)

/**
 * Raw single-image JPEG stream extracted from a PDF page for native subsampled decoding (#61).
 * [rotationDegrees] is the clockwise display rotation (0, 90, 180, or 270) from the image matrix
 * and page `/Rotate` entry combined.
 */
class PdfFastJpeg(
    val bytes: ByteArray,
    val rotationDegrees: Int = 0,
)
