package com.inkvault.core.ui

import androidx.compose.ui.graphics.Color

/**
 * Editorial Gallery design tokens (`UI_DESIGN_SPEC` §2).
 *
 * Three explicit palettes — Warm Paper (light), Graphite Dark, and OLED True Black — with
 * every Material 3 slot bound so default M3 lavender never leaks onto any surface.
 *
 * Restrained semantic micro-signals (`<= 8dp` dots, capsule outlines, or status icons, always
 * paired with shape/text for colour-blind accessibility) and static low-alpha ambient cover glow
 * on hero headers are formally admitted.
 */
object Ink {
    // Legacy/OLED core surface tokens kept for source compatibility with existing components.
    val Black = Color(0xFF000000)
    val Panel = Color(0xFF0C0D0F)
    val PanelRaised = Color(0xFF121417)
    val PanelHigh = Color(0xFF191C21)
    val Hairline = Color.White.copy(alpha = 0.09f)
    val ScrimSolid = Color(0xE6000000)
    val ShimmerBase = Color(0xFF141414)
    val ShimmerHighlight = Color(0xFF1F1F1F)
    val Rule = Color(0xFF2E333D)
    val Accent = Color(0xFF60A5FA)
    val AccentDeep = Color(0xFF172554)
    val Paper = Color(0xFFEDEDED)
    val PaperDim = Color(0xFF8E929C)

    // Reader dark-room chrome tokens (spec §4.4).
    val ReaderIslandBg = Color(0xEB14161A)
    val ReaderIslandBorder = Color.White.copy(alpha = 0.10f)
    val ReaderScrimTop = Color(0xD1000000)
    val CoverBadgeScrim = Color(0xB3000000)

    // Semantic micro-signals — dark / true black (spec §2.2).
    val SignalOnline = Color(0xFF34D399)
    val SignalCaching = Color(0xFF60A5FA)
    val SignalOfflineReady = Color(0xFFA78BFA)
    val SignalWarning = Color(0xFFFBBF24)
    val SignalError = Color(0xFFF87171)
    val Alarm = Color(0xFFF87171)

    // Semantic micro-signals — light (spec §2.2).
    val SignalOnlineLight = Color(0xFF059669)
    val SignalCachingLight = Color(0xFF2563EB)
    val SignalOfflineReadyLight = Color(0xFF7C3AED)
    val SignalWarningLight = Color(0xFFD97706)
    val SignalErrorLight = Color(0xFFDC2626)

    /** OpenType tabular numerals for page counters, file sizes, transfer rates and dates. */
    const val TabularNumbers = "tnum"

    /** Ambient Cover Glow peak opacity feathered into surface (spec §4.1). */
    const val AmbientGlowAlpha = 0.14f
}
