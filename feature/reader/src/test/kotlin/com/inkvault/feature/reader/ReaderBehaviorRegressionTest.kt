package com.inkvault.feature.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import com.inkvault.core.data.BookPrefs
import com.inkvault.core.data.settings.DEFAULT_PAGE_TURN_MS
import com.inkvault.core.data.settings.MIN_PAGE_TURN_MS
import com.inkvault.core.data.settings.ReaderPrefs
import com.inkvault.model.PageLayout
import com.inkvault.model.PageTransition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression tests for reader interaction & defaults:
 * - #21: PageSlider single-tap seek fires onSeek with the tapped page index
 * - #22: PageTransition.NONE / pageTurnMs == 0 enables instant turns; snappier default duration
 * - #23: PDFs respect global ReaderPrefs.pageLayout (default SINGLE) unless overridden per book
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderBehaviorRegressionTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `page slider single tap invokes onSeek with tapped page (#21)`() {
        val seeks = mutableListOf<Int>()
        composeRule.setContent {
            var dragging by remember { mutableStateOf<Float?>(null) }
            PageSlider(
                page = 0,
                pageCount = 100,
                dragging = dragging,
                onDrag = { dragging = it },
                onSeek = { seeks.add(it) },
                seekLabel = "Jump to a page",
                indicator = "Page 1 of 100",
            )
        }

        // Tap at ~75% along the slider track without dragging
        composeRule.onNodeWithContentDescription("Jump to a page").performTouchInput {
            click(Offset(x = width * 0.75f, y = height * 0.5f))
        }
        composeRule.waitForIdle()

        assertTrue("Expected single tap on PageSlider to fire onSeek, got $seeks", seeks.isNotEmpty())
        val sought = seeks.last()
        assertTrue("Expected sought page near 75 (50..95), got $sought", sought in 50..95)
    }

    @Test
    fun `instant page turn activates on NONE transition or zero duration (#22)`() {
        assertEquals(0, MIN_PAGE_TURN_MS)
        assertTrue("DEFAULT_PAGE_TURN_MS should be <= 180ms", DEFAULT_PAGE_TURN_MS in 120..180)
        assertTrue(ReaderPrefs(transition = PageTransition.NONE, pageTurnMs = 160).usesInstantPageTurn())
        assertTrue(ReaderPrefs(transition = PageTransition.SLIDE, pageTurnMs = 0).usesInstantPageTurn())
        assertFalse(ReaderPrefs(transition = PageTransition.SLIDE, pageTurnMs = 160).usesInstantPageTurn())
    }

    @Test
    fun `pdf honours global SINGLE page layout default unless overridden per book (#23)`() {
        val globalSingle = ReaderPrefs(pageLayout = PageLayout.SINGLE)
        val effectivePdf = readingPrefsFor(global = globalSingle, book = null, isPdf = true)
        assertEquals(PageLayout.SINGLE, effectivePdf.pageLayout)

        val globalDouble = ReaderPrefs(pageLayout = PageLayout.DOUBLE)
        val effectivePdfDouble = readingPrefsFor(global = globalDouble, book = null, isPdf = true)
        assertEquals(PageLayout.DOUBLE, effectivePdfDouble.pageLayout)

        val perBookOverride = BookPrefs(bookId = "doc.pdf:1024", pageLayout = PageLayout.CONTINUOUS_VERTICAL.name)
        val effectiveOverridden = readingPrefsFor(global = globalSingle, book = perBookOverride, isPdf = true)
        assertEquals(PageLayout.CONTINUOUS_VERTICAL, effectiveOverridden.pageLayout)
    }
}
