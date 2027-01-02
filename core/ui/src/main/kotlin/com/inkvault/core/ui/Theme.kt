package com.inkvault.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CheckboxColors
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.SelectableChipColors
import androidx.compose.material3.Shapes
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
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
 * Nocturne Glass dark palette (default dark theme).
 * Deep twilight navy-indigo canvas paired with frosted glass tokens in [NocturneGlassPalette].
 */
internal val InkDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF93C5FD),
    onPrimary = Color(0xFF08162B),
    primaryContainer = Color(0xFF1A2A4A),
    onPrimaryContainer = Color(0xFFD6E6FF),
    secondary = Color(0xFFCBD5E1),
    onSecondary = Color(0xFF0F131C),
    secondaryContainer = Color(0xFF1D2333),
    onSecondaryContainer = Color(0xFFF0F3FA),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF1C1404),
    tertiaryContainer = Color(0xFF3B2908),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF090C14),
    onBackground = Color(0xFFF0F3FA),
    surface = Color(0xFF090C14),
    onSurface = Color(0xFFF0F3FA),
    surfaceVariant = Color(0xFF1A2030),
    onSurfaceVariant = Color(0xFF9AA3B5),
    surfaceTint = Color.Transparent,
    surfaceContainerLowest = Color(0xFF06080E),
    surfaceContainerLow = Color(0xFF101420),
    surfaceContainer = Color(0xFF161B2A),
    surfaceContainerHigh = Color(0xFF1D2436),
    surfaceContainerHighest = Color(0xFF262E44),
    outline = Color(0xFF3B445C),
    outlineVariant = Color(0xFF22293C),
    error = Color(0xFFF87171),
    onError = Color(0xFF2B0909),
    errorContainer = Color(0xFF450A0A),
    onErrorContainer = Color(0xFFFECACA),
    inverseSurface = Color(0xFFF0F3FA),
    inverseOnSurface = Color(0xFF090C14),
    inversePrimary = Color(0xFF1D4ED8),
    scrim = Color(0xA6000000),
)

/**
 * OLED True Black palette (UI_DESIGN_SPEC §2.1, Issue #53).
 *
 * 4-tier OLED dark surface hierarchy paired with `1dp` hairline borders (`outlineVariant`):
 * 1. `Canvas` (`background` / `surface` / `surfaceContainerLowest`): `#000000` pure black
 * 2. `SurfaceContainerLow` (`#0C0D0F`): grouped cards and list containers
 * 3. `SurfaceContainer` (`#121417`): input fields, chips, and secondary interactive containers
 * 4. `SurfaceContainerHigh` (`#191C21`): bottom sheets, dialogs, and floating bars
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
    onSurfaceVariant = Color(0xFF9AA0AA),
    surfaceTint = Color.Transparent,
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0C0D0F),
    surfaceContainer = Color(0xFF121417),
    surfaceContainerHigh = Color(0xFF191C21),
    surfaceContainerHighest = Color(0xFF22262C),
    outline = Color(0xFF3E4451),
    outlineVariant = Color(0xFF232730),
    error = Color(0xFFF87171),
    onError = Color(0xFF2B0909),
    errorContainer = Color(0xFF3F0B0B),
    onErrorContainer = Color(0xFFFECACA),
    inverseSurface = Color(0xFFEDEDED),
    inverseOnSurface = Color(0xFF000000),
    inversePrimary = Color(0xFF1D4ED8),
    scrim = Color(0xCC000000),
)

/**
 * Shared InkVault Material 3 component tokens & surface grammar (Issue #53).
 *
 * Centralizes OLED True Black and light-theme styling for form fields, filter chips, filled &
 * outlined buttons, checkboxes, top bars, and card hairlines so no feature screen falls back to
 * low-contrast raw M3 defaults on `#000000`.
 */
object InkDefaults {
    val HairlineWidth: Dp = 1.dp
    val CardCornerRadius: Dp = 16.dp
    val CompactCardCornerRadius: Dp = 12.dp
    val SectionHeaderVerticalPadding: Dp = 6.dp
    val MinTouchTarget: Dp = A11y.MinTouchTarget

    private const val DarkSurfaceLuminanceThreshold = 0.5f

    @Composable
    fun isDarkSurface(): Boolean =
        MaterialTheme.colorScheme.background.luminance() < DarkSurfaceLuminanceThreshold

    /** Subtle `1dp` hairline border separating elevated surfaces from `#000000` canvas. */
    @Composable
    fun cardBorder(selected: Boolean = false): BorderStroke {
        val cs = MaterialTheme.colorScheme
        return BorderStroke(
            width = HairlineWidth,
            color = if (selected) cs.primary else cs.outlineVariant,
        )
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun topAppBarColors(): TopAppBarColors {
        val cs = MaterialTheme.colorScheme
        return TopAppBarDefaults.topAppBarColors(
            containerColor = cs.surface,
            scrolledContainerColor = cs.surfaceContainerLow,
            titleContentColor = cs.onBackground,
            navigationIconContentColor = cs.onBackground,
            actionIconContentColor = cs.onBackground,
        )
    }

    @Composable
    fun outlinedTextFieldColors(): TextFieldColors {
        val cs = MaterialTheme.colorScheme
        return OutlinedTextFieldDefaults.colors(
            focusedTextColor = cs.onSurface,
            unfocusedTextColor = cs.onSurface,
            disabledTextColor = cs.onSurfaceVariant,
            focusedContainerColor = cs.surfaceContainer,
            unfocusedContainerColor = cs.surfaceContainer,
            disabledContainerColor = cs.surfaceContainerLow,
            cursorColor = cs.primary,
            focusedBorderColor = cs.primary,
            unfocusedBorderColor = cs.outline,
            disabledBorderColor = cs.outlineVariant,
            focusedLabelColor = cs.primary,
            unfocusedLabelColor = cs.onSurfaceVariant,
            focusedPlaceholderColor = cs.onSurfaceVariant,
            unfocusedPlaceholderColor = cs.onSurfaceVariant,
            focusedSupportingTextColor = cs.onSurfaceVariant,
            unfocusedSupportingTextColor = cs.onSurfaceVariant,
            focusedTrailingIconColor = cs.onSurfaceVariant,
            unfocusedTrailingIconColor = cs.onSurfaceVariant,
            errorBorderColor = cs.error,
            errorLabelColor = cs.error,
            errorSupportingTextColor = cs.error,
        )
    }

    @Composable
    fun filterChipColors(): SelectableChipColors {
        val cs = MaterialTheme.colorScheme
        return FilterChipDefaults.filterChipColors(
            containerColor = cs.surfaceContainer,
            labelColor = cs.onSurface,
            iconColor = cs.onSurfaceVariant,
            selectedContainerColor = cs.primaryContainer,
            selectedLabelColor = cs.onPrimaryContainer,
            selectedLeadingIconColor = cs.onPrimaryContainer,
        )
    }

    @Composable
    fun filterChipBorder(selected: Boolean): BorderStroke {
        val cs = MaterialTheme.colorScheme
        return BorderStroke(
            width = HairlineWidth,
            color = if (selected) cs.primary else cs.outline,
        )
    }

    @Composable
    fun filledButtonColors(): ButtonColors {
        val cs = MaterialTheme.colorScheme
        return ButtonDefaults.buttonColors(
            containerColor = cs.primary,
            contentColor = cs.onPrimary,
            disabledContainerColor = cs.surfaceContainerHigh,
            disabledContentColor = cs.onSurfaceVariant,
        )
    }

    @Composable
    fun outlinedButtonColors(): ButtonColors {
        val cs = MaterialTheme.colorScheme
        return ButtonDefaults.outlinedButtonColors(
            containerColor = cs.surfaceContainer,
            contentColor = cs.onSurface,
            disabledContentColor = cs.onSurfaceVariant,
        )
    }

    @Composable
    fun outlinedButtonBorder(): BorderStroke =
        BorderStroke(HairlineWidth, MaterialTheme.colorScheme.outline)

    @Composable
    fun checkboxColors(): CheckboxColors {
        val cs = MaterialTheme.colorScheme
        return CheckboxDefaults.colors(
            checkedColor = cs.primary,
            uncheckedColor = cs.onSurfaceVariant,
            checkmarkColor = cs.onPrimary,
        )
    }
}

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
    headlineMedium = type(Body, FontWeight.Medium, 26, 32, -0.02),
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InkVaultTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    trueBlack: Boolean = false,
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
    val glass = when {
        !darkTheme -> WarmPaperGlassPalette
        trueBlack -> TrueBlackGlassPalette
        else -> NocturneGlassPalette
    }
    val softRipple = RippleConfiguration(
        color = if (darkTheme) Color.White else Color(0xFF161A26),
        rippleAlpha = RippleAlpha(
            draggedAlpha = 0.05f,
            focusedAlpha = 0.04f,
            hoveredAlpha = 0.03f,
            pressedAlpha = 0.045f,
        ),
    )
    CompositionLocalProvider(
        LocalInkGlass provides glass,
        LocalRippleConfiguration provides softRipple,
    ) {
        MaterialTheme(colorScheme = scheme, typography = InkTypography, shapes = InkShapes, content = content)
    }
}
