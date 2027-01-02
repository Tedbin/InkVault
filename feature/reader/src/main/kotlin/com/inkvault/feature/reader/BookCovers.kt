package com.inkvault.feature.reader

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.inkvault.core.data.BookFactsDao
import com.inkvault.core.data.TEXT_EPUB_FORMAT
import com.inkvault.core.data.runCatchingCancellable
import com.inkvault.core.decode.DecodeDispatchers
import com.inkvault.core.thumbnails.ThumbRequest
import com.inkvault.model.Page
import com.inkvault.model.RemotePerfRuntime
import com.inkvault.remote.core.REMOTE_URI_SCHEME
import com.inkvault.remote.core.RemoteBookOpener
import com.inkvault.remote.core.RemoteOpenResult
import com.inkvault.remote.core.RemotePdfCoverRenderer
import com.inkvault.source.ComicSource
import com.inkvault.source.pdf.PdfBlockReader
import com.inkvault.source.pdf.PdfDocument
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cover art for the library: a book's cover, opened only when no cache already holds it.
 *
 * Its own cache directory, not the reader's. The reader's pipeline is closed and rebuilt per book,
 * and two pipelines on one directory would race on its disk journal; a cover is also a different
 * product — one image per book at grid size — from the strip's page thumbnails.
 *
 * Supports both local files/SAF documents and remote SMB/FTP archives (`inkvault-remote://`):
 * remote ZIP/CBZ archives read only the ZIP Central Directory and the first cover entry over
 * range reads, then persist the decoded thumbnail into the local disk cache.
 */
@Singleton
class BookCovers @Inject constructor(
    @ApplicationContext private val context: Context,
    private val facts: BookFactsDao,
    private val remoteBookOpener: RemoteBookOpener,
) {
    private val thumbs = ThumbPipelineHolder(File(context.cacheDir, COVER_DIR))

    /** Books are opened a few at a time: a fast fling must not open thirty archives at once. */
    private val opens = Semaphore(MAX_CONCURRENT_OPENS)

    /**
     * The cover of the book at [path], or null when it cannot be read. [key] must change when the
     * file does — a replaced file must not keep its predecessor's cover.
     */
    suspend fun cover(path: String, key: String, widthPx: Int): Bitmap? {
        val request = ThumbRequest(key, 0, ThumbRequest.snapWidth(widthPx))
        val pipeline = thumbs.get()
        pipeline.cached(request)?.let { return it }
        return opens.withPermit {
            runCatchingCancellable {
                val bytes = if (isRemoteBookPath(path)) {
                    extractRemoteCover(path, widthPx)
                } else {
                    extractLocalCover(path, widthPx)
                }
                pipeline.load(OneImage(bytes), request)
            }.getOrNull()
        }
    }

    private suspend fun extractLocalCover(path: String, widthPx: Int): ByteArray =
        withContext(DecodeDispatchers.extract) {
            try {
                context.openBook(bookUri(path)).use { book ->
                    val cover = coverBytes(book, widthPx)
                    // Persist the page count while the book is open: a scan cannot learn
                    // one without opening, and a later rescan must not overwrite it.
                    val count = when (book) {
                        is PdfDocument -> book.pageCount
                        is ComicSource -> book.pages.size
                        else -> null
                    }
                    if (count != null) facts.updatePageCount(path, count)
                    cover
                }
            } catch (e: ReflowableEpubException) {
                // A text book: it belongs with the documents, and its package names a
                // cover image rather than having a first page to show.
                facts.updateFormat(path, TEXT_EPUB_FORMAT)
                textCover(bookUri(path)) ?: throw e
            }
        }

    private suspend fun extractRemoteCover(path: String, widthPx: Int): ByteArray {
        val opened = remoteBookOpener.open(path)
        return withContext(DecodeDispatchers.extract) {
            when (opened) {
                is RemoteOpenResult.Ready -> opened.source.use { source ->
                    val cover = coverBytes(source, widthPx)
                    facts.updatePageCount(path, source.pages.size)
                    cover
                }
                is RemoteOpenResult.ReadyPdf -> extractRemotePdfCover(path, opened, widthPx)
                is RemoteOpenResult.ReadyTextEpub -> {
                    withContext(NonCancellable + DecodeDispatchers.extract) {
                        runCatching { opened.close() }
                    }
                    throw IOException("remote reflowable EPUB cover requires offline cache")
                }
                is RemoteOpenResult.DownloadRequired -> throw IOException(opened.reason)
            }
        }
    }

    private suspend fun extractRemotePdfCover(
        path: String,
        opened: RemoteOpenResult.ReadyPdf,
        widthPx: Int,
    ): ByteArray {
        var transferred = false
        return try {
            val doc = PdfDocument.open(
                reader = PdfBlockReader { offset, length -> opened.reader.readAt(offset, length) },
                sizeBytes = opened.sizeBytes,
                backing = opened,
            )
            transferred = true
            doc.use { pdf ->
                val cover = coverBytes(pdf, widthPx)
                facts.updatePageCount(path, pdf.pageCount)
                cover
            }
        } finally {
            if (!transferred) {
                withContext(NonCancellable + DecodeDispatchers.extract) {
                    runCatching { opened.close() }
                }
            }
        }
    }

    private fun coverBytes(book: Closeable, widthPx: Int): ByteArray = when (book) {
        is PdfDocument -> renderPdfCoverBytes(book, (widthPx * PDF_OVERSAMPLE).coerceAtLeast(MIN_PDF_THUMB_EDGE))
        is ComicSource -> book.openCover().use(InputStream::readBytes)
        else -> throw IOException("not a book")
    }

    private fun textCover(uri: Uri): ByteArray? =
        TextEpubBook.open(context, uri)?.let { book -> book.coverEntryName?.let(book::read) }

    /** One already-read image, shaped as a book so the pipeline caches it like any other. */
    private class OneImage(private val bytes: ByteArray) : ComicSource {
        override val pages = listOf(Page(0, "cover"))
        override fun openPage(index: Int): InputStream = ByteArrayInputStream(bytes)
        override fun close() = Unit
    }

    private companion object {
        const val COVER_DIR = "covers"
        const val MAX_CONCURRENT_OPENS = 3
        const val PDF_OVERSAMPLE = 2
        const val MIN_PDF_THUMB_EDGE = 512
    }
}

internal fun renderPdfCoverBytes(pdf: PdfDocument, targetEdge: Int): ByteArray {
    if (pdf.pageCount <= 0) throw IOException("pdf has no pages")
    // Zero-raster fast path for scanned comic PDFs (no rotation).
    val fast = pdf.extractSingleJpeg(0)
    if (fast != null && fast.rotationDegrees == 0 && fast.bytes.isNotEmpty()) {
        return fast.bytes
    }
    // Software ARGB_8888 preemptible render (never HARDWARE, so Bitmap.compress always succeeds).
    val page = PdfPageImage.open(pdf, 0)
    val bmp = try {
        page.decodeThumbnail(targetEdge)
    } finally {
        page.close()
    } ?: throw IOException("pdf first page thumbnail failed")
    return encodeSoftwareJpeg(bmp)
}

private fun encodeSoftwareJpeg(bmp: Bitmap): ByteArray = ByteArrayOutputStream().use { out ->
    val encoded = try {
        bmp.compress(Bitmap.CompressFormat.JPEG, PDF_THUMB_JPEG_QUALITY, out)
    } finally {
        bmp.recycle()
    }
    out.toByteArray().takeIf { encoded && it.isNotEmpty() }
        ?: throw IOException("pdf cover jpeg compression failed")
}

private const val PDF_THUMB_JPEG_QUALITY = 86

internal fun isRemoteBookPath(path: String): Boolean =
    path.startsWith("$REMOTE_URI_SCHEME://")

/** Applies native PDFium remote block cache and background prefetch chunk tuning at runtime. */
fun configureRemotePdfCache(cacheMaxBytes: Long, prefetchChunkBytes: Int) {
    PdfDocument.configureRemoteCache(cacheMaxBytes, prefetchChunkBytes)
}

private fun bookUri(path: String): Uri =
    if (path.startsWith("content://") || isRemoteBookPath(path)) Uri.parse(path) else Uri.fromFile(File(path))

/**
 * Provides streamed PDF first-page cover rendering to `:feature:remote` without forcing
 * `:remote:core` to depend on Android/PDFium. Serialised via a single-permit semaphore on
 * [DecodeDispatchers.thumbnail] so folder browsing never starves active reader PDFium renders.
 */
@Module
@InstallIn(SingletonComponent::class)
object RemotePdfCoverModule {

    private val pdfCoverGateDual = Semaphore(2)
    private val pdfCoverGateSingle = Semaphore(1)
    private const val REMOTE_PDF_THUMB_EDGE = 360

    @Provides
    @Singleton
    fun remotePdfCoverRenderer(): RemotePdfCoverRenderer = RemotePdfCoverRenderer { opened ->
        val gate = if (RemotePerfRuntime.current.pdfCoverConcurrency <= 1) {
            pdfCoverGateSingle
        } else {
            pdfCoverGateDual
        }
        gate.withPermit {
            withContext(DecodeDispatchers.thumbnail) {
                var transferred = false
                try {
                    val doc = PdfDocument.open(
                        reader = PdfBlockReader { offset, length -> opened.reader.readAt(offset, length) },
                        sizeBytes = opened.sizeBytes,
                        backing = opened,
                    )
                    transferred = true
                    doc.use { pdf -> renderPdfCoverBytes(pdf, REMOTE_PDF_THUMB_EDGE) }
                } finally {
                    if (!transferred) {
                        withContext(NonCancellable + DecodeDispatchers.extract) {
                            runCatching { opened.close() }
                        }
                    }
                }
            }
        }
    }
}
