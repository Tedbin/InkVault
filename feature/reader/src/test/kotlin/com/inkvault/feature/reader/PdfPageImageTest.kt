package com.inkvault.feature.reader

import android.graphics.Bitmap
import android.graphics.Rect
import com.inkvault.core.decode.MemoryBudget
import com.inkvault.core.decode.Tile
import com.inkvault.core.decode.TileGrid
import com.inkvault.source.pdf.PdfFastJpeg
import com.inkvault.source.pdf.PdfOutlineEntry
import com.inkvault.source.pdf.PdfPageSize
import com.inkvault.source.pdf.RenderedPageSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PdfPageImageTest {

    private class RecordingPdfSource(
        private val size: PdfPageSize = PdfPageSize(595f, 842f), // A4 in points
        private val fastJpeg: PdfFastJpeg? = null,
    ) : RenderedPageSource {
        data class RenderCall(
            val pageIndex: Int,
            val tile: Rect,
            val scale: Float,
            val preemptible: Boolean = false,
        )

        val calls = mutableListOf<RenderCall>()

        override val pageCount: Int = 1

        override fun pageSize(pageIndex: Int): PdfPageSize = size

        override fun renderTile(pageIndex: Int, tile: Rect, scale: Float, flags: Int): Bitmap =
            renderTile(pageIndex, tile, scale, flags, preemptible = false)

        override fun renderTile(
            pageIndex: Int,
            tile: Rect,
            scale: Float,
            flags: Int,
            preemptible: Boolean,
        ): Bitmap {
            calls += RenderCall(pageIndex, Rect(tile), scale, preemptible)
            return Bitmap.createBitmap(tile.width(), tile.height(), Bitmap.Config.ARGB_8888)
        }

        override fun extractSingleJpeg(pageIndex: Int): PdfFastJpeg? = fastJpeg

        override fun outline(): List<PdfOutlineEntry> = emptyList()

        override fun close() = Unit
    }

    @Test fun `decodeTile passes high vector scale at 8x and 16x zoom well beyond old 300 DPI cap`() {
        val oldScale300Dpi = 300f / 72f
        val source = RecordingPdfSource()
        val page = PdfPageImage.open(source, 0)

        // Fit-to-screen base scale for 1080px phone width against the 1200 DPI virtual canvas.
        val fitScale = 1080f / page.width.toFloat()

        // 8x deep zoom
        val sample8x = TileGrid.sampleSizeFor(fitScale * 8f)
        val tile8x = Tile(col = 0, row = 0, left = 0, top = 0, right = 512, bottom = 512, sampleSize = sample8x)
        assertNotNull(page.decodeTile(tile8x))
        val call8x = source.calls.last()
        assertTrue(
            "expected 8x vector scale (${call8x.scale}) > old 300 DPI scale ($oldScale300Dpi)",
            call8x.scale > oldScale300Dpi,
        )

        // 16x deep zoom
        val sample16x = TileGrid.sampleSizeFor(fitScale * 16f)
        val tile16x = Tile(col = 0, row = 0, left = 0, top = 0, right = 512, bottom = 512, sampleSize = sample16x)
        assertNotNull(page.decodeTile(tile16x))
        val call16x = source.calls.last()
        assertEquals(1, sample16x)
        assertEquals(1200f / 72f, call16x.scale, 1e-4f)
        assertTrue(
            "expected 16x vector scale (${call16x.scale}) >= 8x (${call8x.scale})",
            call16x.scale >= call8x.scale,
        )
    }

    @Test fun `decodeTile caps oversized tile pixel area to prevent OOM`() {
        val source = RecordingPdfSource()
        val page = PdfPageImage.open(source, 0)

        val oversized = Tile(col = 0, row = 0, left = 0, top = 0, right = 4096, bottom = 4096, sampleSize = 1)
        assertNotNull(page.decodeTile(oversized))
        val call = source.calls.last()
        val renderedPixels = call.tile.width().toLong() * call.tile.height().toLong()
        assertTrue(
            "rendered tile pixels ($renderedPixels) must not exceed MAX_TILE_PIXELS (${PdfPageImage.MAX_TILE_PIXELS})",
            renderedPixels <= PdfPageImage.MAX_TILE_PIXELS,
        )
        assertTrue(
            "scale should be scaled down proportionally when capping tile area",
            call.scale < PdfPageImage.SCALE,
        )
    }

    @Test fun `estimatedResidentBytes bills base layer only and stays far below MemoryBudget floor`() {
        val source = RecordingPdfSource()
        val page = PdfPageImage.open(source, 0)

        val fullVirtualBytes = MemoryBudget.bytesForPage(page.width, page.height)
        assertTrue(
            "1200 DPI virtual full-page raster ($fullVirtualBytes) should exceed floor",
            fullVirtualBytes > MemoryBudget.FLOOR_BYTES,
        )
        assertTrue(
            "estimatedResidentBytes (${page.estimatedResidentBytes}) must be far below FLOOR_BYTES (${MemoryBudget.FLOOR_BYTES})",
            page.estimatedResidentBytes < MemoryBudget.FLOOR_BYTES / 10,
        )
        assertTrue(
            "prefetch should fit multiple PDF pages under FLOOR_BYTES",
            MemoryBudget.FLOOR_BYTES / page.estimatedResidentBytes >= 10,
        )
    }

    @Test fun `decodeThumbnail renders as preemptible while decodeBase stays high priority`() {
        val source = RecordingPdfSource()
        val page = PdfPageImage.open(source, 0)

        assertNotNull(page.decodeThumbnail(256))
        assertTrue("crop thumbnail render must be preemptible", source.calls.last().preemptible)

        assertNotNull(page.decodeBase(1080, 1920))
        assertTrue("visible base render must remain high priority", !source.calls.last().preemptible)
    }

    @Test fun `single-image JPEG fast path activates and respects rotation dimensions`() {
        val fakeBytes = ByteArray(1024) { it.toByte() }
        val source0 = RecordingPdfSource(fastJpeg = PdfFastJpeg(fakeBytes, rotationDegrees = 0))
        val page0 = PdfPageImage.open(source0, 0) { 5689 to 8000 }
        assertTrue("eligible single-image JPEG page must use fast path", page0.isFastJpeg)
        assertEquals(5689, page0.width)
        assertEquals(8000, page0.height)
        assertTrue(page0.estimatedResidentBytes >= fakeBytes.size.toLong())

        val source90 = RecordingPdfSource(fastJpeg = PdfFastJpeg(fakeBytes, rotationDegrees = 90))
        val page90 = PdfPageImage.open(source90, 0) { 5689 to 8000 }
        assertTrue(page90.isFastJpeg)
        assertEquals(8000, page90.width)
        assertEquals(5689, page90.height)
    }

    @Test fun `ineligible or corrupt JPEG falls back cleanly to PDFium virtual grid`() {
        val plainSource = RecordingPdfSource(fastJpeg = null)
        val plainPage = PdfPageImage.open(plainSource, 0)
        assertFalse(plainPage.isFastJpeg)

        val corruptSource = RecordingPdfSource(fastJpeg = PdfFastJpeg(byteArrayOf(1, 2, 3, 4), 0))
        val fallbackPage = PdfPageImage.open(corruptSource, 0) { null }
        assertFalse("corrupt JPEG bounds must fall back to PDFium", fallbackPage.isFastJpeg)
        assertTrue(fallbackPage.width > 0 && fallbackPage.height > 0)
    }

    @Test fun `mapDisplayRectToRaw maps 0, 90, 180, and 270 degree tile rects accurately`() {
        val r0 = PdfPageImage.mapDisplayRectToRaw(Rect(10, 20, 110, 220), 1000, 2000, 0)
        assertEquals(Rect(10, 20, 110, 220), r0)

        // 90 deg CW: display (2000x1000), raw (1000x2000) -> top-left display [0,100]x[0,200] = raw [0,200]x[1900,2000]
        val r90 = PdfPageImage.mapDisplayRectToRaw(Rect(0, 0, 100, 200), 1000, 2000, 90)
        assertEquals(Rect(0, 1900, 200, 2000), r90)

        // 180 deg: display [10,110]x[20,220] -> raw [890,990]x[1780,1980]
        val r180 = PdfPageImage.mapDisplayRectToRaw(Rect(10, 20, 110, 220), 1000, 2000, 180)
        assertEquals(Rect(890, 1780, 990, 1980), r180)

        // 270 deg CW: display [0,100]x[0,200] -> raw [800,1000]x[0,100]
        val r270 = PdfPageImage.mapDisplayRectToRaw(Rect(0, 0, 100, 200), 1000, 2000, 270)
        assertEquals(Rect(800, 0, 1000, 100), r270)
    }
}
