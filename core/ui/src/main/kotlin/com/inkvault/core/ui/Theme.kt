package com.inkvault.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * Warm Paper light palette (UI_DESIGN_SPEC §2.1).
 * Every Material 3 ColorScheme slot is bound explicitly so default M3 purple/lavender never leaks.
 */
internal val InkLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF1D4ED8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF3F3F46),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE7E5DE),
    onSecondaryContainer = Color(0xFF161618),
    tertiary = Color(0xFFB45309),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF78350F),
    background = Color(0xFFF6F5F1),
    onBackground = Color(0xFF161618),
    surface = Color(0xFFF6F5F1),
    onSurface = Color(0xFF161618),
    surfaceVariant = Color(0xFFECEAE3),
    onSurfaceVariant = Color(0xFF57575F),
    surfaceTint = Color.Transparent,
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF0EEE8),
    surfaceContainerHigh = Color(0xFFE6E3DA),
    surfaceContainerHighest = Color(0xFFDCD8CE),
    outline = Color(0xFFC7C3B8),
    outlineVariant = Color(0xFFE5E2D9),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
    inverseSurface = Color(0xFF161618),
    inverseOnSurface = Color(0xFFF6F5F1),
    inversePrimary = Color(0xFF93C5FD),
    scrim = Color(0x66000000),
)

/**
 * Graphite Dark palette (UI_DESIGN_SPEC §2.1).
 */
internal val InkDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF08162B),
    primaryContainer = Color(0xFF172554),
    onPrimaryContainer = Color(0xFFBFDBFE),
    secondary = Color(0xFFCBD5E1),
    onSecondary = Color(0xFF111317),
    secondaryContainer = Color(0xFF242830),
    onSecondaryContainer = Color(0xFFF2F3F5),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF1C1404),
    tertiaryContainer = Color(0xFF3B2908),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF101113),
    onBackground = Color(0xFFF2F3F5),
    surface = Color(0xFF101113),
    onSurface = Color(0xFFF2F3F5),
    surfaceVariant = Color(0xFF23262C),
    onSurfaceVariant = Color(0xFF969AA4),
    surfaceTint = Color.Transparent,
    surfaceContainerLowest = Color(0xFF0B0C0E),
    surfaceContainerLow = Color(0xFF16181C),
    surfaceContainer = Color(0xFF1C1F24),
    surfaceContainerHigh = Color(0xFF242830),
    surfaceContainerHighest = Color(0xFF2D323C),
    outline = Color(0xFF3B404B),
    outlineVariant = Color(0xFF232730),
    error = Color(0xFFF87171),
    onError = Color(0xFF2B0909),
    errorContainer = Color(0xFF450A0A),
    onErrorContainer = Color(0xFFFECACA),
    inverseSurface = Color(0xFFF2F3F5),
    inverseOnSurface = Color(0xFF101113),
    inversePrimary = Color(0xFF1D4ED8),
    scrim = Color(0xA6000000),
)

/**
 * OLED True Black palette (UI_DESIGN_SPEC §2.1).
 */
internal val InkTrueBlackColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF60A5FA),
    onPrimary = Color(0xFF08162B),
    primaryContainer = Color(0xFF172554),
    onPrimaryContainer = Color(0xFFBFDBFE),
    secondary = Color(0xFFCBD5E1),
    onSecondary = Color(0xFF111317),
    secondaryContainer = Color(0xFF1A1D22),
    onSecondaryContainer = Color(0xFFEDEDED),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF1C1404),
    tertiaryContainer = Color(0xFF2B1E06),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF000000),
    onBackground = Color(0xFFEDEDED),
    surface = Color(0xFF000000),
    onSurface = Color(0xFFEDEDED),
    surfaceVariant = Color(0xFF17191D),
    onSurfaceVariant = Color(0xFF8E929C),
    surfaceTint = Color.Transparent,
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0C0D0F),
    surfaceContainer = Color(0xFF121417),
    surfaceContainerHigh = Color(0xFF191C21),
    surfaceContainerHighest = Color(0xFF22262C),
    outline = Color(0xFF2E333D),
    outlineVariant = Color(0xFF1A1D24),
    error = Color(0xFFF87171),
    onError = Color(0xFF2B0909),
    errorContainer = Color(0xFF3F0B0B),
    onErrorContainer = Color(0xFFFECACA),
    inverseSurface = Color(0xFFEDEDED),
    inverseOnSurface = Color(0xFF000000),
    inversePrimary = Color(0xFF1D4ED8),
    scrim = Color(0xCC000000),
)

/** System sans-serif throughout: native CJK/Latin parity with zero APK font overhead. */
private val Body = FontFamily.SansSerif

private fun type(family: FontFamily, weight: FontWeight, size: Int, line: Int, tracking: Double = 0.0) =
    TextStyle(
        fontFamily = family,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = line.sp,
        letterSpacing = tracking.em,
    )

private val InkTypography = Typography(
    displayLarge = type(Body, FontWeight.SemiBold, 44, 52, -0.02),
    displayMedium = type(Body, FontWeight.SemiBold, 36, 44, -0.02),
    displaySmall = type(Body, FontWeight.SemiBold, 30, 36, -0.02),
    headlineLarge = type(Body, FontWeight.SemiBold, 30, 36, -0.02),
    headlineMedium = type(Body, FontWeight.SemiBold, 26, 32, -0.02),
    headlineSmall = type(Body, FontWeight.SemiBold, 22, 28, -0.015),
    titleLarge = type(Body, FontWeight.SemiBold, 20, 26, -0.01),
    titleMedium = type(Body, FontWeight.SemiBold, 16, 22, -0.01),
    titleSmall = type(Body, FontWeight.Medium, 14, 19, 0.0),
    bodyLarge = type(Body, FontWeight.Normal, 15, 22, 0.0),
    bodyMedium = type(Body, FontWeight.Normal, 13, 18, 0.01),
    bodySmall = type(Body, FontWeight.Normal, 12, 16, 0.015),
    labelLarge = type(Body, FontWeight.SemiBold, 14, 18, 0.01),
    labelMedium = type(Body, FontWeight.Medium, 12, 16, 0.02),
    labelSmall = type(Body, FontWeight.SemiBold, 11, 14, 0.03),
)

/** Crisp Editorial Gallery radii (spec §2.4): 8dp covers, 12dp compact cards, 16dp cards, 24dp islands/sheets. */
private val InkShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun InkVaultTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    trueBlack: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    var scheme = when {
        dynamicColor && darkTheme -> dynamicDarkColorScheme(context)
        dynamicColor -> dynamicLightColorScheme(context)
        darkTheme && trueBlack -> InkTrueBlackColorScheme
        darkTheme -> InkDarkColorScheme
        else -> InkLightColorScheme
    }
    // Dynamic colour dark schemes are charcoal; lock canvas to #000000 when OLED True Black is on.
    if (darkTheme && trueBlack) {
        scheme = scheme.copy(
            background = Ink.Black,
            surface = Ink.Black,
            surfaceContainerLowest = Ink.Black,
        )
    }
    MaterialTheme(colorScheme = scheme, typography = InkTypography, shapes = InkShapes, content = content)
}
