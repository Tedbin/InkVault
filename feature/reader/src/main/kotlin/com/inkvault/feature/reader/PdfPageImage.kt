package com.inkvault.feature.reader

import android.graphics.Bitmap
import android.graphics.Rect
import com.inkvault.core.decode.MemoryBudget
import com.inkvault.core.decode.PageImage
import com.inkvault.core.decode.Tile
import com.inkvault.source.pdf.RenderedPageSource
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * A PDF page as the reader's [PageImage]: drawn by PDFium on demand instead of decoded from bytes.
 *
 * A PDF page has no pixels of its own, so it is given a high virtual raster grid at [SOURCE_DPI]
 * (covering 8x-16x deep vector zoom). The tile grid and sample sizes work identically to a comic
 * archive, while [estimatedResidentBytes] bills only the screen-sized base layer so the high DPI
 * virtual canvas never starves [com.inkvault.core.decode.PrefetchEngine].
 */
internal class PdfPageImage private constructor(
    private val document: RenderedPageSource,
    private val pageIndex: Int,
    override val width: Int,
    override val height: Int,
) : PageImage {

    override val estimatedResidentBytes: Long
        get() {
            val (baseW, baseH) = PageImage.fitInside(width, height, BASE_BUDGET_WIDTH, BASE_BUDGET_HEIGHT)
            return MemoryBudget.bytesForPage(baseW, baseH)
        }

    override fun decodeBase(targetWidth: Int, targetHeight: Int): Bitmap {
        val (w, h) = PageImage.fitInside(width, height, targetWidth, targetHeight)
        return document.renderTile(pageIndex, Rect(0, 0, w, h), SCALE * w / width).uploadForDraw()
    }

    override fun decodeTile(tile: Tile): Bitmap? {
        val n = tile.sampleSize.coerceAtLeast(1)
        val rawLeft = tile.left / n
        val rawTop = tile.top / n
        val rawRight = ceilDiv(tile.right, n)
        val rawBottom = ceilDiv(tile.bottom, n)
        val rawW = (rawRight - rawLeft).coerceAtLeast(1)
        val rawH = (rawBottom - rawTop).coerceAtLeast(1)
        val baseScale = SCALE / n
        val area = rawW.toLong() * rawH.toLong()
        val (region, renderScale) = if (area > MAX_TILE_PIXELS) {
            val factor = sqrt(MAX_TILE_PIXELS.toDouble() / area.toDouble()).toFloat()
            val cappedLeft = (rawLeft * factor).toInt()
            val cappedTop = (rawTop * factor).toInt()
            val cappedW = (rawW * factor).toInt().coerceAtLeast(1)
            val cappedH = (rawH * factor).toInt().coerceAtLeast(1)
            Rect(cappedLeft, cappedTop, cappedLeft + cappedW, cappedTop + cappedH) to (baseScale * factor)
        } else {
            Rect(rawLeft, rawTop, rawRight, rawBottom) to baseScale
        }
        return runCatching { document.renderTile(pageIndex, region, renderScale).uploadForDraw() }.getOrNull()
    }

    /** Crop-detection thumbnail: PDFium renders to a software bitmap, so no readback stall. */
    override fun decodeThumbnail(targetEdge: Int): Bitmap? {
        // Deliberately NOT uploadForDraw: the crop path reads these pixels back with getPixels,
        // which a HARDWARE bitmap cannot serve without a GPU stall (or at all). Display pixels
        // upload once; thumbnails are read back every time.
        val (w, h) = PageImage.fitInside(width, height, targetEdge, targetEdge)
        return runCatching {
            document.renderTile(pageIndex, Rect(0, 0, w, h), SCALE * w / width, flags = 0, preemptible = true)
        }.getOrNull()
    }

    /** The document owns every native resource; a page holds none. */
    override fun close() = Unit

    companion object {
        /** High virtual vector resolution: crisp text through 8x-16x deep zoom on phones. */
        internal const val SOURCE_DPI = 1200f
        internal const val POINTS_PER_INCH = 72f
        internal const val SCALE = SOURCE_DPI / POINTS_PER_INCH

        /** Screen-sized base layer box used for [estimatedResidentBytes] prefetch billing. */
        internal const val BASE_BUDGET_WIDTH = 1440
        internal const val BASE_BUDGET_HEIGHT = 2560

        /** Hard per-tile pixel ceiling (1 MP = 4 MB ARGB_8888) to prevent OOM on oversized tiles. */
        internal const val MAX_TILE_PIXELS = 1024L * 1024L

        /** Reads the page size, which is the only work opening a page does. Throws for a bad page. */
        fun open(document: RenderedPageSource, pageIndex: Int): PdfPageImage {
            val size = document.pageSize(pageIndex)
            return PdfPageImage(
                document, pageIndex, ceil(size.width * SCALE).toInt(), ceil(size.height * SCALE).toInt(),
            )
        }

        private fun ceilDiv(a: Int, b: Int) = (a + b - 1) / b
    }
}

/**
 * Hands a freshly rendered PDF tile to the GPU on the calling thread, returning what to draw.
 *
 * PDFium renders into CPU memory — the JNI layer can only `lockPixels` a mutable software
 * bitmap, so unlike the archive path (which decodes straight to `ALLOCATOR_HARDWARE`) every
 * PDF tile starts life as software. Drawing software pixels uploads them on the frame that
 * first needs them, which is what `dumpsys gfxinfo` counts as a slow bitmap upload and what
 * janks page turns. Copying to `HARDWARE` here instead performs that same upload on the
 * decode thread that just rendered the tile, so the frame only binds an already resident
 * texture; [Bitmap.prepareToDraw] primes it before the tile reaches the base cache or tile
 * cache. Takes ownership of [this]: the software original is recycled once the copy lands,
 * since a base layer is several MB and holding both would double every PDF page.
 *
 * Two paths deliberately bypass this: [PdfDocument.renderTileInto] requires a mutable
 * software bitmap for the caller's pool, and thumbnails stay software because the crop path
 * reads them back. When the hardware copy fails the software original is returned untouched —
 * a slow upload beats no tile.
 *
 * @param copyToHardware the allocation itself, a parameter only so tests can fail it on the
 *   JVM where every allocation succeeds; callers always take the default.
 */
internal fun Bitmap.uploadForDraw(
    copyToHardware: (Bitmap) -> Bitmap? = { source -> source.copy(Bitmap.Config.HARDWARE, false) },
): Bitmap {
    if (config == Bitmap.Config.HARDWARE) {
        prepareToDraw()
        return this
    }
    val hardware = runCatching { copyToHardware(this) }.getOrNull() ?: return this
    recycle()
    hardware.prepareToDraw()
    return hardware
}
