package com.inkvault.core.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated Acceptance Gate (UI_DESIGN_SPEC §7.1, Issue #53):
 * - Zero Material 3 default lavender/purple leakage in Light, Dark, and OLED True Black schemes.
 * - WCAG AA contrast >= 4.5:1 for body/onSurface/onPrimary pairs across all 4 OLED surface tiers.
 * - OLED True Black canvas strictly locked to #000000 with monotonic surface ladder.
 */
class ThemeTokensTest {

    private val forbiddenM3Defaults = setOf(
        Color(0xFFE8DEF8), // M3 light secondaryContainer
        Color(0xFFF7F2FA), // M3 light surfaceContainerLow
        Color(0xFF6750A4), // M3 light primary
        Color(0xFFD0BCFF), // M3 dark primary
        Color(0xFFFEF7FF), // M3 light surface
        Color(0xFFF3EDF7), // M3 light surfaceContainer
        Color(0xFFECE6F0), // M3 light surfaceContainerHigh
        Color(0xFFE6E0E9), // M3 light surfaceContainerHighest
        Color(0xFF4A4458), // M3 dark secondaryContainer
        Color(0xFFCCC2DC), // M3 dark secondary
    )

    private fun allSlots(s: ColorScheme): Map<String, Color> = mapOf(
        "primary" to s.primary,
        "onPrimary" to s.onPrimary,
        "primaryContainer" to s.primaryContainer,
        "onPrimaryContainer" to s.onPrimaryContainer,
        "secondary" to s.secondary,
        "onSecondary" to s.onSecondary,
        "secondaryContainer" to s.secondaryContainer,
        "onSecondaryContainer" to s.onSecondaryContainer,
        "tertiary" to s.tertiary,
        "onTertiary" to s.onTertiary,
        "tertiaryContainer" to s.tertiaryContainer,
        "onTertiaryContainer" to s.onTertiaryContainer,
        "background" to s.background,
        "onBackground" to s.onBackground,
        "surface" to s.surface,
        "onSurface" to s.onSurface,
        "surfaceVariant" to s.surfaceVariant,
        "onSurfaceVariant" to s.onSurfaceVariant,
        "surfaceContainerLowest" to s.surfaceContainerLowest,
        "surfaceContainerLow" to s.surfaceContainerLow,
        "surfaceContainer" to s.surfaceContainer,
        "surfaceContainerHigh" to s.surfaceContainerHigh,
        "surfaceContainerHighest" to s.surfaceContainerHighest,
        "outline" to s.outline,
        "outlineVariant" to s.outlineVariant,
        "error" to s.error,
        "onError" to s.onError,
        "errorContainer" to s.errorContainer,
        "onErrorContainer" to s.onErrorContainer,
        "inverseSurface" to s.inverseSurface,
        "inverseOnSurface" to s.inverseOnSurface,
        "inversePrimary" to s.inversePrimary,
    )

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = maxOf(fg.luminance().toDouble(), bg.luminance().toDouble())
        val l2 = minOf(fg.luminance().toDouble(), bg.luminance().toDouble())
        return (l1 + 0.05) / (l2 + 0.05)
    }

    @Test fun `zero default Material 3 purple leakage across all three schemes`() {
        val schemes = mapOf(
            "WarmPaper" to InkLightColorScheme,
            "GraphiteDark" to InkDarkColorScheme,
            "OledTrueBlack" to InkTrueBlackColorScheme,
        )
        for ((name, scheme) in schemes) {
            for ((slot, color) in allSlots(scheme)) {
                assertFalse(
                    "$name.$slot leaked default M3 purple $color",
                    color in forbiddenM3Defaults,
                )
            }
        }
    }

    @Test fun `oled true black locks canvas slots to pure black and maintains 4-tier surface ladder`() {
        val s = InkTrueBlackColorScheme
        assertEquals(Color(0xFF000000), s.background)
        assertEquals(Color(0xFF000000), s.surface)
        assertEquals(Color(0xFF000000), s.surfaceContainerLowest)
        assertTrue(s.surfaceContainerLowest.luminance() < s.surfaceContainerLow.luminance())
        assertTrue(s.surfaceContainerLow.luminance() < s.surfaceContainer.luminance())
        assertTrue(s.surfaceContainer.luminance() < s.surfaceContainerHigh.luminance())
        assertTrue(s.surfaceContainerHigh.luminance() < s.surfaceContainerHighest.luminance())
    }

    @Test fun `wcag aa contrast ratios hold across all schemes and oled surface tiers`() {
        val schemes = mapOf(
            "WarmPaper" to InkLightColorScheme,
            "GraphiteDark" to InkDarkColorScheme,
            "OledTrueBlack" to InkTrueBlackColorScheme,
        )
        for ((name, s) in schemes) {
            assertTrue("$name onBackground/background", contrastRatio(s.onBackground, s.background) >= 4.5)
            assertTrue("$name onSurface/surface", contrastRatio(s.onSurface, s.surface) >= 4.5)
            assertTrue("$name onSurface/surfaceContainerLow", contrastRatio(s.onSurface, s.surfaceContainerLow) >= 4.5)
            assertTrue("$name onSurface/surfaceContainer", contrastRatio(s.onSurface, s.surfaceContainer) >= 4.5)
            assertTrue(
                "$name onSurface/surfaceContainerHigh",
                contrastRatio(s.onSurface, s.surfaceContainerHigh) >= 4.5,
            )
            assertTrue("$name onSurfaceVariant/surface", contrastRatio(s.onSurfaceVariant, s.surface) >= 4.5)
            assertTrue(
                "$name onSurfaceVariant/surfaceContainerLow",
                contrastRatio(s.onSurfaceVariant, s.surfaceContainerLow) >= 4.5,
            )
            assertTrue(
                "$name onSurfaceVariant/surfaceContainer",
                contrastRatio(s.onSurfaceVariant, s.surfaceContainer) >= 4.5,
            )
            assertTrue("$name onPrimary/primary", contrastRatio(s.onPrimary, s.primary) >= 4.5)
            assertTrue(
                "$name onPrimaryContainer/primaryContainer",
                contrastRatio(s.onPrimaryContainer, s.primaryContainer) >= 4.5,
            )
            assertTrue(
                "$name onSecondaryContainer/secondaryContainer",
                contrastRatio(s.onSecondaryContainer, s.secondaryContainer) >= 4.5,
            )
            assertTrue("$name onError/error", contrastRatio(s.onError, s.error) >= 4.5)
            assertTrue("$name primary/surface >= 3.0", contrastRatio(s.primary, s.surface) >= 3.0)
        }
    }

    @Test fun `shared ink defaults enforce hairline border and minimum touch targets`() {
        assertEquals(1.dp, InkDefaults.HairlineWidth)
        assertTrue(InkDefaults.MinTouchTarget >= 48.dp)
        assertEquals(16.dp, InkDefaults.CardCornerRadius)
        assertEquals(12.dp, InkDefaults.CompactCardCornerRadius)
    }
}
