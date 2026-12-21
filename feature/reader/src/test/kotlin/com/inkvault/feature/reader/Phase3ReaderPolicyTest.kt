package com.inkvault.feature.reader

import com.inkvault.model.PageLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3ReaderPolicyTest {

    @Test
    fun `landscape reader panel height is strictly capped to avoid covering top bar`() {
        val landscapeMax = readerPanelMaxHeightDp(screenHeightDp = 412, isLandscape = true)
        assertTrue("Expected <= 174dp in 412dp landscape, got $landscapeMax", landscapeMax <= 174)
        val portraitMax = readerPanelMaxHeightDp(screenHeightDp = 892, isLandscape = false)
        assertTrue(portraitMax > landscapeMax)
        val highDpiPortraitMax = readerPanelMaxHeightDp(screenHeightDp = 792, isLandscape = false)
        assertTrue(
            "Expected >= 480dp on 640 dpi 792dp viewport, got $highDpiPortraitMax",
            highDpiPortraitMax >= 480,
        )
    }

    @Test
    fun `pdf mode exposes all comic page layouts including continuous vertical strip`() {
        val pdfLayouts = availablePageLayouts(isPdf = true)
        assertTrue(PageLayout.CONTINUOUS_VERTICAL in pdfLayouts)
        assertTrue(PageLayout.SINGLE in pdfLayouts)

        val comicLayouts = availablePageLayouts(isPdf = false)
        assertEquals(comicLayouts, pdfLayouts)
    }

    @Test
    fun `adjacent book buttons hide when neither prev nor next exists`() {
        assertFalse(shouldShowAdjacentBookButtons(hasPrev = false, hasNext = false))
        assertTrue(shouldShowAdjacentBookButtons(hasPrev = true, hasNext = false))
        assertTrue(shouldShowAdjacentBookButtons(hasPrev = false, hasNext = true))
    }

    @Test
    fun `wifi next volume prefetch triggers only in final 20 percent on wifi`() {
        assertFalse(
            shouldTriggerNextVolumePrefetch(
                currentPage = 70, pageCount = 100,
                wifiPrefetchEnabled = true, isOnWifi = true, hasNextVolume = true,
            ),
        )
        assertTrue(
            shouldTriggerNextVolumePrefetch(
                currentPage = 79, pageCount = 100,
                wifiPrefetchEnabled = true, isOnWifi = true, hasNextVolume = true,
            ),
        )
        assertFalse(
            shouldTriggerNextVolumePrefetch(
                currentPage = 90, pageCount = 100,
                wifiPrefetchEnabled = true, isOnWifi = false, hasNextVolume = true,
            ),
        )
        assertFalse(
            shouldTriggerNextVolumePrefetch(
                currentPage = 90, pageCount = 100,
                wifiPrefetchEnabled = false, isOnWifi = true, hasNextVolume = true,
            ),
        )
    }

    @Test
    fun `pdf full text search finds case insensitive matches with snippets`() {
        val pages = listOf(
            "Introduction to Editorial Gallery design.",
            "Chapter 2 discusses InkVault typography and InkVault color tokens.",
            "Appendix with no match.",
        )
        val hits = searchPdfPages(pages, "inkvault")
        assertEquals(1, hits.size)
        assertEquals(1, hits[0].pageIndex)
        assertEquals(2, hits[0].matchCount)
        assertTrue(hits[0].snippet.contains("InkVault"))
    }

    @Test
    fun `pdf content crop computes symmetric inset bounds`() {
        val rect = computePdfContentCrop(pageWidth = 1000, pageHeight = 1500, marginFraction = 0.06f)
        assertNotNull(rect)
        assertEquals(60, rect!!.left)
        assertEquals(90, rect.top)
        assertEquals(940, rect.right)
        assertEquals(1410, rect.bottom)

        assertNull(computePdfContentCrop(0, 1000))
        assertNull(computePdfContentCrop(1000, 1500, marginFraction = 0f))
    }
}
