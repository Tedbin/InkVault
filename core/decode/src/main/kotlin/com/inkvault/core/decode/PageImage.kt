package com.inkvault.core.decode

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.os.Trace
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * One page as the reader draws it: a size in source pixels, a whole-page base layer at a chosen
 * size, and tiles of that source grid at a subsample. Scans decode these from bytes; a rendered
 * format (PDF) draws them, with a source resolution it picks for itself.
 */
interface PageImage : Closeable {
    val width: Int
    val height: Int

    /**
     * Estimated resident byte footprint for [PrefetchEngine] budgeting. Bitmap scans default to
     * full-page ARGB_8888; vector pages (PDF) override this to bill only their base layer so high
     * virtual DPI zoom grids never starve prefetch.
     */
    val estimatedResidentBytes: Long
        get() = MemoryBudget.bytesForPage(width, height)

    /** Whole page fit inside the target box, never above source resolution. */
    fun decodeBase(targetWidth: Int, targetHeight: Int): Bitmap

    /** One tile at its own subsample, or null when it cannot be produced. */
    fun decodeTile(tile: Tile): Bitmap?

    /**
     * Whole page fit inside a [targetEdge]×[targetEdge] box, software-allocated. The crop path
     * reads this back for [com.inkvault.core.gpu.CropMath.detect]; a HARDWARE bitmap cannot be
     * read back without a GPU→CPU stall, so the thumbnail forces ALLOCATOR_SOFTWARE.
     */
    fun decodeThumbnail(targetEdge: Int): Bitmap?

    companion object {
        /**
         * Hard safety limits for a single whole-page base bitmap: keeps every base texture within
         * mobile GPU `GL_MAX_TEXTURE_SIZE` (4096 px) and well below Android `RecordingCanvas`'s
         * 100 MiB draw ceiling (8 MP ARGB_8888 = 32 MiB). Ultra-tall webtoon pages stay crisp via
         * viewport-clipped [TileGrid] tiles.
         */
        const val MAX_SAFE_BASE_EDGE = 4096
        const val MAX_SAFE_BASE_PIXELS = 8L * 1024L * 1024L

        /** Clamps (w, h) proportionally so neither edge nor total pixel area exceeds safe canvas limits. */
        fun clampSafeBase(w: Int, h: Int): Pair<Int, Int> {
            if (w <= 0 || h <= 0) return w to h
            var scale = 1.0
            val longest = maxOf(w, h)
            if (longest > MAX_SAFE_BASE_EDGE) {
                scale = minOf(scale, MAX_SAFE_BASE_EDGE.toDouble() / longest)
            }
            val pixels = w.toLong() * h.toLong()
            if (pixels > MAX_SAFE_BASE_PIXELS) {
                scale = minOf(scale, kotlin.math.sqrt(MAX_SAFE_BASE_PIXELS.toDouble() / pixels))
            }
            if (scale >= 1.0) return w to h
            return maxOf(1, (w * scale).toInt()) to maxOf(1, (h * scale).toInt())
        }

        /** Scales (w,h) to fit inside the target box, preserving aspect ratio. */
        fun fitInside(w: Int, h: Int, boxW: Int, boxH: Int): Pair<Int, Int> {
            if (w <= 0 || h <= 0 || boxW <= 0 || boxH <= 0) return w to h
            val scale = minOf(boxW.toFloat() / w, boxH.toFloat() / h)
            // Never upscale at decode time: enlarging is the GPU's job (§4), and decoding
            // above source resolution burns memory for no additional detail.
            if (scale >= 1f) return w to h
            return maxOf(1, (w * scale).toInt()) to maxOf(1, (h * scale).toInt())
        }

        /**
         * Never throws for corrupt input: if bounds decode to width<=0||height<=0 the
         * returned object is corrupt and callers must treat it as unreadable
         * (check width/height, do not cache), but [from] itself still returns.
         */
        fun from(bytes: ByteArray): PageImage {
            Trace.beginSection("absx.headerParse")
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val rd = runCatching {
                    BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
                }.getOrNull()
                return EncodedPageImage(bytes, bounds.outWidth, bounds.outHeight, rd)
            } finally {
                Trace.endSection()
            }
        }
    }
}

/**
 * One page's compressed bytes plus the two decoders the reader needs.
 *
 * The compressed bytes stay resident (about 1 MB for a real scan) because both the base layer
 * and every tile decode from them. Re-extracting from the archive per tile would put archive
 * I/O inside the zoom interaction, which the §3 budget cannot absorb.
 */
private class EncodedPageImage(
    private val bytes: ByteArray,
    override val width: Int,
    override val height: Int,
    private val regionDecoder: BitmapRegionDecoder?,
) : PageImage {

    /**
     * Whole page at display size. `setTargetSize` decodes straight to the size we need —
     * decoding full-res and downscaling would cost ~24 MB and a copy per page (§3).
     */
    override fun decodeBase(targetWidth: Int, targetHeight: Int): Bitmap {
        Trace.beginSection("absx.baseDecode")
        try {
            val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                val (fitW, fitH) = PageImage.fitInside(info.size.width, info.size.height, targetWidth, targetHeight)
                val (w, h) = PageImage.clampSafeBase(fitW, fitH)
                decoder.setTargetSize(w, h)
                // Hardware allocation is unchanged; correction remains a draw-time shader.
                decoder.allocator = ImageDecoder.ALLOCATOR_HARDWARE
                decoder.isMutableRequired = false
            }
        } finally {
            Trace.endSection()
        }
    }

    /**
     * Crop-detection thumbnail: software-allocated so it can be read back without a GPU stall.
     * The base layer stays HARDWARE for the display path; only the crop thumb is forced SOFTWARE.
     */
    override fun decodeThumbnail(targetEdge: Int): Bitmap? {
        val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return runCatching {
            ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                val (w, h) = PageImage.fitInside(info.size.width, info.size.height, targetEdge, targetEdge)
                decoder.setTargetSize(w, h)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
        }.getOrNull()
    }

    /** Returns null if the region decoder is unavailable. */
    override fun decodeTile(tile: Tile): Bitmap? {
        val rd = regionDecoder ?: return null
        // BitmapRegionDecoder is not thread-safe; tiles decode on a pool while the
        // base layer may decode concurrently, so all region access takes one monitor.
        synchronized(this) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = tile.sampleSize
                inPreferredConfig = Bitmap.Config.HARDWARE
            }
            val rect = android.graphics.Rect(tile.left, tile.top, tile.right, tile.bottom)
            return runCatching { rd.decodeRegion(rect, opts) }.getOrElse {
                // Some encoders reject HARDWARE for region decode. Fall back to ARGB_8888 —
                // never RGB_565, which the brief forbids outright.
                runCatching {
                    rd.decodeRegion(rect, BitmapFactory.Options().apply {
                        inSampleSize = tile.sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    })
                }.getOrNull()
            }
        }
    }

    override fun close() {
        regionDecoder?.recycle()
    }
}
