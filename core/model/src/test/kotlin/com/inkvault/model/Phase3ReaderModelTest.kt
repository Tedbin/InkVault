package com.inkvault.model

import org.junit.Assert.assertEquals
import org.junit.Test

class Phase3ReaderModelTest {

    @Test
    fun `landscape auto dual promotes single page to double with cover`() {
        assertEquals(
            PageLayout.DOUBLE_WITH_COVER,
            PageLayout.SINGLE.forScreen(landscape = true, autoDualInLandscape = true),
        )
        assertEquals(
            PageLayout.SINGLE,
            PageLayout.SINGLE.forScreen(landscape = true, autoDualInLandscape = false),
        )
        assertEquals(
            PageLayout.SINGLE,
            PageLayout.SINGLE.forScreen(landscape = false, autoDualInLandscape = true),
        )
    }

    @Test
    fun `spread shift offset toggles solo cover pairing`() {
        val unshifted = Spreads.of(pageCount = 5, layout = PageLayout.DOUBLE, shiftOffset = false)
        assertEquals(listOf(0..1, 2..3, 4..4), unshifted)

        val shifted = Spreads.of(pageCount = 5, layout = PageLayout.DOUBLE, shiftOffset = true)
        assertEquals(listOf(0..0, 1..2, 3..4), shifted)
    }

    @Test
    fun `spread range formatting handles single and double page spreads`() {
        assertEquals("1 / 10", Spreads.formatRange(0..0, 10))
        assertEquals("2–3 / 10", Spreads.formatRange(1..2, 10))
    }

    @Test
    fun `tap zone presets map zones to expected actions`() {
        assertEquals(TapAction.NEXT, TapZone.MIDDLE_RIGHT.actionFor(TapZonePreset.CLASSIC))
        assertEquals(TapAction.PREV, TapZone.MIDDLE_LEFT.actionFor(TapZonePreset.CLASSIC))
        assertEquals(TapAction.MENU, TapZone.CENTER.actionFor(TapZonePreset.CLASSIC))

        assertEquals(TapAction.NEXT, TapZone.BOTTOM_LEFT.actionFor(TapZonePreset.L_SHAPED))
        assertEquals(TapAction.PREV, TapZone.TOP_LEFT.actionFor(TapZonePreset.L_SHAPED))

        assertEquals(TapAction.PREV, TapZone.TOP_CENTER.actionFor(TapZonePreset.TOP_BOTTOM))
        assertEquals(TapAction.NEXT, TapZone.BOTTOM_CENTER.actionFor(TapZonePreset.TOP_BOTTOM))

        assertEquals(TapAction.NEXT, TapZone.MIDDLE_LEFT.actionFor(TapZonePreset.INVERTED))
        assertEquals(TapAction.PREV, TapZone.MIDDLE_RIGHT.actionFor(TapZonePreset.INVERTED))
    }
}
