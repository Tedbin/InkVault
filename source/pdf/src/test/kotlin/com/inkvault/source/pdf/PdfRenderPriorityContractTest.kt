package com.inkvault.source.pdf

import android.graphics.Bitmap
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract tests verifying that the M2b-A `preemptible` parameter and
 * JNI signatures remain intact and backwards-compatible without loading native libs.
 */
class PdfRenderPriorityContractTest {

    @Test fun `Pdfium nativeRenderTile includes preemptible boolean before bitmap`() {
        val method = Pdfium::class.java.getDeclaredMethod(
            "nativeRenderTile",
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Bitmap::class.java,
        )
        assertEquals(Boolean::class.javaPrimitiveType, method.returnType)
    }

    @Test fun `PdfBlockReader readAt keeps JNI signature (JI)byteArray`() {
        val method = PdfBlockReader::class.java.getDeclaredMethod(
            "readAt",
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        assertEquals(ByteArray::class.java, method.returnType)
    }

    @Test fun `RenderedPageSource preserves 4-arg renderTile and adds 5-arg preemptible overload`() {
        val legacy = RenderedPageSource::class.java.getDeclaredMethod(
            "renderTile",
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Float::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val preemptible = RenderedPageSource::class.java.getDeclaredMethod(
            "renderTile",
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Float::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        assertEquals(Bitmap::class.java, legacy.returnType)
        assertEquals(Bitmap::class.java, preemptible.returnType)
    }

    @Test fun `PdfDocument exposes renderTileInto with preemptible parameter and default bridge`() {
        val direct = PdfDocument::class.java.getDeclaredMethod(
            "renderTileInto",
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Float::class.javaPrimitiveType,
            Bitmap::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        assertNotNull(direct)

        val defaultBridge = PdfDocument::class.java.getDeclaredMethod(
            "renderTileInto\$default",
            PdfDocument::class.java,
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Float::class.javaPrimitiveType,
            Bitmap::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Any::class.java,
        )
        assertNotNull(defaultBridge)
    }

    @Test fun `legacy 4-arg RenderedPageSource implementation compiles and inherits 5-arg overload`() {
        val impl = object : RenderedPageSource {
            override val pageCount: Int = 1
            override fun pageSize(pageIndex: Int) = PdfPageSize(612f, 792f)
            override fun renderTile(pageIndex: Int, tile: Rect, scale: Float, flags: Int): Bitmap {
                throw UnsupportedOperationException("stub")
            }
            override fun outline(): List<PdfOutlineEntry> = emptyList()
            override fun close() = Unit
        }
        assertTrue(impl.pageCount == 1)
        impl.prefetchPage(0)
    }

    @Test fun `RenderedPageSource exposes prefetchPage hook for remote PDF warming`() {
        val method = RenderedPageSource::class.java.getDeclaredMethod(
            "prefetchPage",
            Int::class.javaPrimitiveType,
        )
        assertTrue(method.returnType == Void.TYPE)
    }

    @Test fun `pdfium_jni serializes FPDFAvail staging, preempts background prefetch, and pins active epoch`() {
        val candidates = listOf(
            java.io.File("src/main/cpp/pdfium_jni.c"),
            java.io.File("source/pdf/src/main/cpp/pdfium_jni.c"),
        )
        val jniFile = candidates.firstOrNull { it.isFile }
        assertNotNull("pdfium_jni.c must exist", jniFile)
        val src = jniFile!!.readText()
        assertTrue(
            "avail_lock must serialize CPDF_DataAvail staging",
            src.contains("pthread_mutex_t avail_lock"),
        )
        assertTrue(
            "preemptible staging must non-blocking trylock avail_lock",
            src.contains("pthread_mutex_trylock(&d->avail_lock)"),
        )
        assertTrue(
            "background staging must check should_preempt_stage",
            src.contains("should_preempt_stage(d)"),
        )
        assertTrue(
            "LRU eviction must protect active_stage_epoch blocks",
            src.contains("d->block_epoch[b] == d->active_stage_epoch"),
        )
    }

    @Test fun `Pdfium nativeCancel and RenderedPageSource cancelPending contract exist`() {
        val jniCancel = Pdfium::class.java.getDeclaredMethod(
            "nativeCancel",
            Long::class.javaPrimitiveType,
        )
        assertEquals(Void.TYPE, jniCancel.returnType)

        val sourceCancel = RenderedPageSource::class.java.getDeclaredMethod("cancelPending")
        assertEquals(Void.TYPE, sourceCancel.returnType)
    }

    @Test fun `pdfium_jni supports lock-free cancel, periodic document recycle, and heap purge`() {
        val candidates = listOf(
            java.io.File("src/main/cpp/pdfium_jni.c"),
            java.io.File("source/pdf/src/main/cpp/pdfium_jni.c"),
        )
        val jniFile = candidates.firstOrNull { it.isFile }
        assertNotNull("pdfium_jni.c must exist", jniFile)
        val src = jniFile!!.readText()
        assertTrue("nativeCancel must exist", src.contains("Pdfium_nativeCancel"))
        assertTrue("periodic document recycle must exist", src.contains("recycle_document_if_needed"))
        assertTrue("native heap purge must exist", src.contains("purge_native_heap"))
    }

    @Test fun `pdfium_jni pins doc blocks, guards preemptible recycle, recovers doc, and logs decode errors`() {
        val candidates = listOf(
            java.io.File("src/main/cpp/pdfium_jni.c"),
            java.io.File("source/pdf/src/main/cpp/pdfium_jni.c"),
        )
        val jniFile = candidates.firstOrNull { it.isFile }
        assertNotNull("pdfium_jni.c must exist", jniFile)
        val src = jniFile!!.readText()
        assertTrue("doc blocks must be pinned across recycles", src.contains("block_pinned"))
        assertTrue("preemptible renders must guard recycle", src.contains("active_preemptible_renders"))
        assertTrue("huge PDFs must recycle every 1 page", src.contains("RECYCLE_INTERVAL_HUGE"))
        assertTrue("null doc recovery must exist", src.contains("ensure_doc_locked"))
        assertTrue("nativeRenderTile must log structured failure diagnostics", src.contains("nativeRenderTile failed"))
        assertTrue("jni_read_at must log Java exceptions", src.contains("jni_read_at exception"))
    }

    @Test fun `Pdfium nativeExtractSingleJpeg and RenderedPageSource extractSingleJpeg contract exist`() {
        val jni = Pdfium::class.java.getDeclaredMethod(
            "nativeExtractSingleJpeg",
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            IntArray::class.java,
        )
        assertEquals(ByteArray::class.java, jni.returnType)

        val rps = RenderedPageSource::class.java.getDeclaredMethod(
            "extractSingleJpeg",
            Int::class.javaPrimitiveType,
        )
        assertEquals(PdfFastJpeg::class.java, rps.returnType)
    }

    @Test fun `pdfium_jni implements single-image DCTDecode fast path with eligibility checks and byte recycle cap`() {
        val candidates = listOf(
            java.io.File("src/main/cpp/pdfium_jni.c"),
            java.io.File("source/pdf/src/main/cpp/pdfium_jni.c"),
        )
        val jniFile = candidates.firstOrNull { it.isFile }
        assertNotNull("pdfium_jni.c must exist", jniFile)
        val src = jniFile!!.readText()
        assertTrue("nativeExtractSingleJpeg must exist", src.contains("Pdfium_nativeExtractSingleJpeg"))
        assertTrue("must verify single page object", src.contains("FPDFPage_CountObjects"))
        assertTrue("must verify DCTDecode filter", src.contains("\"DCTDecode\""))
        assertTrue("must reject transparent/soft-mask objects", src.contains("FPDFPageObj_HasTransparency"))
        assertTrue("must inspect image matrix", src.contains("FPDFPageObj_GetMatrix"))
        assertTrue("must extract raw JPEG stream", src.contains("FPDFImageObj_GetImageDataRaw"))
        assertTrue("must bound fast-path doc recycle by bytes", src.contains("FAST_JPEG_RECYCLE_BYTES"))
    }

    @Test fun `pdfium_jni guards FPDF_LoadPage against mid-parse cancel SIGTRAP`() {
        val candidates = listOf(
            java.io.File("src/main/cpp/pdfium_jni.c"),
            java.io.File("source/pdf/src/main/cpp/pdfium_jni.c"),
        )
        val jniFile = candidates.firstOrNull { it.isFile }
        assertNotNull("pdfium_jni.c must exist", jniFile)
        val src = jniFile!!.readText()
        assertTrue("in_load_page guard must exist in PdfDoc", src.contains("in_load_page"))
        assertTrue(
            "get_block_remote must not abort on cancel while FPDF_LoadPage is active",
            src.contains("is_cancelled(d) && !d->in_load_page"),
        )
        assertTrue(
            "jni_read_at_ex must allow in-flight FPDF_LoadPage reads to finish cleanly",
            src.contains("jni_read_at_ex(d, req_off, chunk, req_len, d->in_load_page)"),
        )
    }
}
