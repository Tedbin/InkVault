package com.inkvault.source.pdf

import android.graphics.Bitmap
import java.io.IOException

/**
 * Random-access block reader callback passed to PDFium's `FPDF_FILEACCESS` for streaming
 * remote PDFs (SMB, FTP, cloud) without downloading the whole file to disk first.
 *
 * The JNI signature of [readAt] is `(JI)[B` — do not rename or change parameter types without
 * updating `pdfium_jni.c`.
 */
fun interface PdfBlockReader {
    @Throws(IOException::class)
    fun readAt(offset: Long, length: Int): ByteArray
}

/**
 * Thin JNI surface. Stateful, unlike the libarchive bridge — see pdfium_jni.c for why a
 * document is held open rather than re-opened per call.
 *
 * Nothing here validates its arguments; [PdfDocument] owns that, and owns the handle
 * lifetime. Calling any of these with a stale handle is a use-after-free.
 */
internal object Pdfium {
    init {
        System.loadLibrary("pdfium")
        System.loadLibrary("inkvault_pdf")
    }

    @JvmStatic external fun nativeOpen(fd: Int, password: ByteArray?, errorOut: IntArray): Long

    @JvmStatic external fun nativeOpenCallback(
        reader: PdfBlockReader,
        fileLen: Long,
        password: ByteArray?,
        errorOut: IntArray,
    ): Long

    @JvmStatic external fun nativeCancel(handle: Long)
    @JvmStatic external fun nativeClose(handle: Long)
    @JvmStatic external fun nativePageCount(handle: Long): Int

    /** Writes width and height in points into [out]; returns false if the page is unreadable. */
    @JvmStatic external fun nativePageSize(handle: Long, index: Int, out: FloatArray): Boolean

    @JvmStatic external fun nativeRenderTile(
        handle: Long,
        pageIndex: Int,
        tileLeft: Int,
        tileTop: Int,
        scaledWidth: Int,
        scaledHeight: Int,
        flags: Int,
        preemptible: Boolean,
        bitmap: Bitmap,
    ): Boolean

    /**
     * Extracts raw compressed JPEG bytes for an eligible single-image DCTDecode page (#61).
     * Writes `[rotationDegrees, flipX, flipY]` into [transformOut]; returns null to fall back.
     */
    @JvmStatic external fun nativeExtractSingleJpeg(
        handle: Long,
        pageIndex: Int,
        transformOut: IntArray,
    ): ByteArray?

    /** Warms remote SMB blocks for [pageIndex] into the bounded native LRU cache (#49). */
    @JvmStatic external fun nativePrefetchPage(handle: Long, pageIndex: Int): Boolean

    /** `{String[] titles, int[] depths, int[] pageIndices}`, equal length, pre-order. */
    @JvmStatic external fun nativeOutline(handle: Long): Array<Any>?

    /** Updates process-wide remote LRU cache ceiling and prefetch chunk size in native PDFium. */
    @JvmStatic external fun nativeConfigureRemoteCache(cacheMaxBytes: Long, prefetchChunkBytes: Int)
}
