package com.absolutex.core.ui

import androidx.compose.ui.graphics.Color

/**
 * Ink Editorial OLED v2 palette (amended from the original pure-monochrome manifesto).
 *
 * True-black `#000000` canvas + three flat dark-grey tonal steps (`#0D0D0D` / `#161616` /
 * `#202020`) separated by `1dp` hairlines (`white @ 9%`) rather than drop shadows or real-time
 * frosted-glass blurs (which cost GPU render passes at 120 Hz and break headless screenshot
 * determinism). Restrained semantic micro-signals (`<= 8dp` dots, capsule outlines, or subtle
 * labels, always paired with distinct icon shapes / text for colour-blind accessibility) and
 * static `alpha = 0.16` ambient cover glow on hero/detail headers are formally admitted.
 */
object Ink {
    val Black = Color(0xFF000000)
    val Panel = Color(0xFF0D0D0D)
    val PanelRaised = Color(0xFF161616)
    val PanelHigh = Color(0xFF202020)
    val Hairline = Color.White.copy(alpha = 0.09f)
    val ScrimSolid = Color(0xE6000000)
    val ShimmerBase = Color(0xFF141414)
    val ShimmerHighlight = Color(0xFF1F1F1F)
    val Rule = Color(0xFF3A3A3A)
    val Accent = Color(0xFFF5F5F5)
    val AccentDeep = Color(0xFF303030)
    val Paper = Color(0xFFEDEDED)
    val PaperDim = Color(0xFF9E9E9E)

    // Restrained semantic micro-signals (never used as large card fills).
    val SignalOnline = Color(0xFF34D399)
    val SignalCaching = Color(0xFF60A5FA)
    val SignalOfflineReady = Color(0xFFA78BFA)
    val SignalWarning = Color(0xFFFBBF24)
    val Alarm = Color(0xFFFF6B5B)

    /** OpenType tabular numerals for page counters, file sizes, transfer rates and dates. */
    const val TabularNumbers = "tnum"

    /** Ambient Cover Glow peak opacity feathered into [Black]. */
    const val AmbientGlowAlpha = 0.16f
}
