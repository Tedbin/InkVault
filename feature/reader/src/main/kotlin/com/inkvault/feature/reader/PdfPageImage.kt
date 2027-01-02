package com.inkvault.feature.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import com.inkvault.core.decode.MemoryBudget
import com.inkvault.core.decode.PageImage
import com.inkvault.core.decode.Tile
import com.inkvault.source.pdf.PdfFastJpeg
import com.inkvault.source.pdf.RenderedPageSource
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * A PDF page as the reader's [PageImage]: either a single-image JPEG fast path decoded directly
 * with Android's subsampled [ImageDecoder] / [BitmapRegionDecoder] (#61), or drawn by PDFium on
 * demand onto a high virtual raster grid at [SOURCE_DPI] (covering 8x-16x deep vector zoom).
 */
internal class PdfPageImage private constructor(
    private val document: RenderedPageSource,
    private val pageIndex: Int,
    override val width: Int,
    override val height: Int,
    private val fast: FastJpegState? = null,
) : PageImage {

    /** True when this page uses the single-image JPEG XObject fast path (#61). */
    internal val isFastJpeg: Boolean get() = fast != null

    override val estimatedResidentBytes: Long
        get() {
            val (baseW, baseH) = PageImage.fitInside(width, height, BASE_BUDGET_WIDTH, BASE_BUDGET_HEIGHT)
            val baseBytes = MemoryBudget.bytesForPage(baseW, baseH)
            return baseBytes + (fast?.jpeg?.bytes?.size?.toLong() ?: 0L)
        }

    override fun decodeBase(targetWidth: Int, targetHeight: Int): Bitmap {
        val (fitW, fitH) = PageImage.fitInside(width, height, targetWidth, targetHeight)
        val (w, h) = PageImage.clampSafeBase(fitW, fitH)
        fast?.decodeBase(w, h)?.let { return it }
        val renderScale = pdfiumScaleForWidth(w)
        return document.renderTile(pageIndex, Rect(0, 0, w, h), renderScale).uploadForDraw()
    }

    override fun decodeTile(tile: Tile): Bitmap? {
        fast?.decodeTile(tile)?.let { return it }
        val n = tile.sampleSize.coerceAtLeast(1)
        val rawLeft = tile.left / n
        val rawTop = tile.top / n
        val rawRight = ceilDiv(tile.right, n)
        val rawBottom = ceilDiv(tile.bottom, n)
        val rawW = (rawRight - rawLeft).coerceAtLeast(1)
        val rawH = (rawBottom - rawTop).coerceAtLeast(1)
        val baseScale = pdfiumVirtualScale() / n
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

    /**
     * Renders one full-width horizontal strip band at exact screen density ([renderWidth] px wide)
     * in a single PDFium call, avoiding power-of-two oversampling and multi-column image
     * re-decompression on tall webtoon PDFs.
     */
    internal fun decodeStripBand(
        bandTop: Int,
        bandHeight: Int,
        renderWidth: Int,
    ): Bitmap? {
        if (renderWidth <= 0 || bandHeight <= 0) return null
        val fastState = fast
        return if (fastState != null) {
            val srcTop = (bandTop.toLong() * width / renderWidth).toInt().coerceIn(0, height)
            val srcBottom = ((bandTop + bandHeight).toLong() * width / renderWidth).toInt()
                .coerceIn(srcTop, height)
            if (srcBottom <= srcTop) {
                null
            } else {
                val sample = (width / renderWidth).coerceAtLeast(1).takeHighestOneBit()
                fastState.decodeTile(Tile(0, bandTop, 0, srcTop, width, srcBottom, sample))
            }
        } else {
            val renderScale = pdfiumScaleForWidth(renderWidth)
            val region = Rect(0, bandTop, renderWidth, bandTop + bandHeight)
            runCatching { document.renderTile(pageIndex, region, renderScale).uploadForDraw() }.getOrNull()
        }
    }

    /** Crop-detection thumbnail: software bitmap so the crop path can read pixels without a GPU stall. */
    override fun decodeThumbnail(targetEdge: Int): Bitmap? {
        val (w, h) = PageImage.fitInside(width, height, targetEdge, targetEdge)
        fast?.decodeThumbnail(w, h)?.let { return it }
        val renderScale = pdfiumScaleForWidth(w)
        return runCatching {
            document.renderTile(pageIndex, Rect(0, 0, w, h), renderScale, flags = 0, preemptible = true)
        }.getOrNull()
    }

    override fun close() {
        fast?.close()
    }

    private fun pdfiumVirtualScale(): Float {
        if (fast == null) return SCALE
        val size = document.pageSize(pageIndex)
        return if (size.width > 0f) width.toFloat() / size.width else SCALE
    }

    private fun pdfiumScaleForWidth(targetWidth: Int): Float =
        if (fast == null) {
            SCALE * targetWidth / width
        } else {
            val size = document.pageSize(pageIndex)
            if (size.width > 0f) targetWidth.toFloat() / size.width else SCALE * targetWidth / width
        }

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

        internal const val ROT_90 = 90
        internal const val ROT_180 = 180
        internal const val ROT_270 = 270
        private const val FULL_CIRCLE = 360

        /**
         * Opens a PDF page, taking the single-image JPEG fast path when eligible (#61) and
         * falling back seamlessly to PDFium's virtual raster grid otherwise.
         */
        fun open(
            document: RenderedPageSource,
            pageIndex: Int,
            parseJpegBounds: (ByteArray) -> Pair<Int, Int>? = ::decodeJpegBounds,
        ): PdfPageImage {
            val fastJpeg = runCatching { document.extractSingleJpeg(pageIndex) }.getOrNull()
            if (fastJpeg != null) {
                val bounds = parseJpegBounds(fastJpeg.bytes)
                if (bounds != null && bounds.first > 0 && bounds.second > 0) {
                    val rot = normalizeRotation(fastJpeg.rotationDegrees)
                    val (dispW, dispH) = if (rot == ROT_90 || rot == ROT_270) {
                        bounds.second to bounds.first
                    } else {
                        bounds.first to bounds.second
                    }
                    return PdfPageImage(
                        document = document,
                        pageIndex = pageIndex,
                        width = dispW,
                        height = dispH,
                        fast = FastJpegState(
                            jpeg = PdfFastJpeg(fastJpeg.bytes, rot),
                            rawWidth = bounds.first,
                            rawHeight = bounds.second,
                        ),
                    )
                }
            }
            val size = document.pageSize(pageIndex)
            return PdfPageImage(
                document = document,
                pageIndex = pageIndex,
                width = ceil(size.width * SCALE).toInt(),
                height = ceil(size.height * SCALE).toInt(),
            )
        }

        internal fun normalizeRotation(degrees: Int): Int =
            when (((degrees % FULL_CIRCLE) + FULL_CIRCLE) % FULL_CIRCLE) {
                ROT_90 -> ROT_90
                ROT_180 -> ROT_180
                ROT_270 -> ROT_270
                else -> 0
            }

        /**
         * Maps a tile rectangle in upright display pixel coordinates back to raw unrotated JPEG
         * pixel coordinates for [BitmapRegionDecoder.decodeRegion].
         */
        internal fun mapDisplayRectToRaw(
            rect: Rect,
            rawWidth: Int,
            rawHeight: Int,
            rotationDegrees: Int,
        ): Rect {
            val rot = normalizeRotation(rotationDegrees)
            val mapped = when (rot) {
                ROT_90 -> Rect(rect.top, rawHeight - rect.right, rect.bottom, rawHeight - rect.left)
                ROT_180 -> Rect(
                    rawWidth - rect.right,
                    rawHeight - rect.bottom,
                    rawWidth - rect.left,
                    rawHeight - rect.top,
                )
                ROT_270 -> Rect(rawWidth - rect.bottom, rect.left, rawWidth - rect.top, rect.right)
                else -> Rect(rect.left, rect.top, rect.right, rect.bottom)
            }
            return Rect(
                mapped.left.coerceIn(0, rawWidth),
                mapped.top.coerceIn(0, rawHeight),
                mapped.right.coerceIn(0, rawWidth),
                mapped.bottom.coerceIn(0, rawHeight),
            )
        }

        private fun decodeJpegBounds(bytes: ByteArray): Pair<Int, Int>? {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            return if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        }

        private fun ceilDiv(a: Int, b: Int) = (a + b - 1) / b
    }
}

/**
 * Holds a single-image JPEG XObject's compressed bytes and lazy [BitmapRegionDecoder] for native
 * subsampled base and viewport-tile decoding without invoking PDFium's full-page rasteriser (#61).
 */
private class FastJpegState(
    val jpeg: PdfFastJpeg,
    private val rawWidth: Int,
    private val rawHeight: Int,
) {
    private var regionDecoder: BitmapRegionDecoder? = null
    private var regionDecoderTried = false
    private var closed = false

    fun decodeBase(targetWidth: Int, targetHeight: Int): Bitmap? {
        val rot = jpeg.rotationDegrees
        val (rawTargetW, rawTargetH) = if (rot == PdfPageImage.ROT_90 || rot == PdfPageImage.ROT_270) {
            targetHeight to targetWidth
        } else {
            targetWidth to targetHeight
        }
        return runCatching {
            val src = ImageDecoder.createSource(ByteBuffer.wrap(jpeg.bytes))
            val decoded = ImageDecoder.decodeBitmap(src) { decoder, _, _ ->
                decoder.setTargetSize(rawTargetW, rawTargetH)
                decoder.allocator = if (rot == 0) {
                    ImageDecoder.ALLOCATOR_HARDWARE
                } else {
                    ImageDecoder.ALLOCATOR_SOFTWARE
                }
                decoder.isMutableRequired = false
            }
            if (rot == 0) decoded else rotateBitmap(decoded, rot).uploadForDraw()
        }.getOrNull()
    }

    fun decodeThumbnail(targetWidth: Int, targetHeight: Int): Bitmap? {
        val rot = jpeg.rotationDegrees
        val (rawTargetW, rawTargetH) = if (rot == PdfPageImage.ROT_90 || rot == PdfPageImage.ROT_270) {
            targetHeight to targetWidth
        } else {
            targetWidth to targetHeight
        }
        return runCatching {
            val src = ImageDecoder.createSource(ByteBuffer.wrap(jpeg.bytes))
            val decoded = ImageDecoder.decodeBitmap(src) { decoder, _, _ ->
                decoder.setTargetSize(rawTargetW, rawTargetH)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
            if (rot == 0) decoded else rotateBitmap(decoded, rot)
        }.getOrNull()
    }

    fun decodeTile(tile: Tile): Bitmap? {
        val rot = jpeg.rotationDegrees
        val rawRect = PdfPageImage.mapDisplayRectToRaw(
            rect = Rect(tile.left, tile.top, tile.right, tile.bottom),
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            rotationDegrees = rot,
        )
        if (rawRect.isEmpty) return null
        return synchronized(this) {
            if (closed) return@synchronized null
            val rd = ensureRegionDecoderLocked() ?: return@synchronized null
            val sample = tile.sampleSize.coerceAtLeast(1)
            val preferred = if (rot == 0) Bitmap.Config.HARDWARE else Bitmap.Config.ARGB_8888
            val decoded = runCatching {
                rd.decodeRegion(
                    rawRect,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = preferred
                    },
                )
            }.getOrElse {
                runCatching {
                    rd.decodeRegion(
                        rawRect,
                        BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        },
                    )
                }.getOrNull()
            } ?: return@synchronized null
            if (rot == 0) decoded else rotateBitmap(decoded, rot).uploadForDraw()
        }
    }

    fun close() {
        synchronized(this) {
            closed = true
            regionDecoder?.recycle()
            regionDecoder = null
        }
    }

    private fun ensureRegionDecoderLocked(): BitmapRegionDecoder? {
        if (!regionDecoderTried) {
            regionDecoderTried = true
            regionDecoder = runCatching {
                BitmapRegionDecoder.newInstance(jpeg.bytes, 0, jpeg.bytes.size)
            }.getOrNull()
        }
        return regionDecoder
    }

    private fun rotateBitmap(source: Bitmap, rotationDegrees: Int): Bitmap {
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (rotated !== source) source.recycle()
        return rotated
    }
}

/**
 * Hands a freshly rendered PDF tile to the GPU on the calling thread, returning what to draw.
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
