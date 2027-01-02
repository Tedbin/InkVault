@file:Suppress("TooManyFunctions", "MagicNumber")

package com.inkvault.core.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Unified 4-tier corner radius hierarchy enforced across every module.
 * Eliminates mismatched nested radii (e.g. 24dp card wrapping 16dp cover).
 */
object InkRadius {
    /** R1: 2:3 book covers, thumbnails, and cover placeholders. */
    val Poster: Dp = 10.dp

    /** R2: Top-bar glass icon buttons, active dock pills, inputs, chips. */
    val Control: Dp = 14.dp

    /** R3: Standard glass cards, history rows, grouped settings/server cards. */
    val Card: Dp = 18.dp

    /** R4: Floating glass bottom dock, reader floating islands, sheets, dialogs. */
    val Dock: Dp = 26.dp
}

/**
 * Single source of truth for atmospheric backdrops, frosted glass surfaces,
 * luminous hairline rims, circular icon badges, progress tracks, and high-contrast CTAs.
 */
@Immutable
data class InkGlassPalette(
    val isDark: Boolean,
    val backdropBase: Color,
    val backdropGlowTopEnd: Color,
    val backdropGlowBottomStart: Color,
    val cardFill: Color,
    val cardBorder: Color,
    val elevatedFill: Color,
    val elevatedBorder: Color,
    val pillFill: Color,
    val pillActiveFill: Color,
    val pillActiveBorder: Color,
    val badgeFill: Color,
    val badgeBorder: Color,
    val divider: Color,
    val accentIce: Color,
    val progressTrack: Color,
    val progressFill: Color,
    val ctaFill: Color,
    val ctaContent: Color,
    val coverPlaceholderFill: Color,
    val coverRim: Color,
)

/** Nocturne Glass — silky deep twilight violet-navy atmospheric dark palette. */
val NocturneGlassPalette = InkGlassPalette(
    isDark = true,
    backdropBase = Color(0xFF090C14),
    backdropGlowTopEnd = Color(0xFF26183D).copy(alpha = 0.36f),
    backdropGlowBottomStart = Color(0xFF10223E).copy(alpha = 0.30f),
    cardFill = Color.White.copy(alpha = 0.052f),
    cardBorder = Color.White.copy(alpha = 0.135f),
    elevatedFill = Color(0xE8101420),
    elevatedBorder = Color.White.copy(alpha = 0.17f),
    pillFill = Color.White.copy(alpha = 0.065f),
    pillActiveFill = Color.White.copy(alpha = 0.13f),
    pillActiveBorder = Color.White.copy(alpha = 0.25f),
    badgeFill = Color.White.copy(alpha = 0.07f),
    badgeBorder = Color.White.copy(alpha = 0.16f),
    divider = Color.White.copy(alpha = 0.08f),
    accentIce = Color(0xFFA8CBFF),
    progressTrack = Color.White.copy(alpha = 0.15f),
    progressFill = Color(0xFFB5D4FF),
    ctaFill = Color(0xFFF0F3FA),
    ctaContent = Color(0xFF0B0E16),
    coverPlaceholderFill = Color.White.copy(alpha = 0.055f),
    coverRim = Color.White.copy(alpha = 0.13f),
)

/** OLED True Black — pure #000000 canvas paired with the exact same glass card grammar. */
val TrueBlackGlassPalette = InkGlassPalette(
    isDark = true,
    backdropBase = Color(0xFF000000),
    backdropGlowTopEnd = Color.Transparent,
    backdropGlowBottomStart = Color.Transparent,
    cardFill = Color(0xFF0E1016),
    cardBorder = Color.White.copy(alpha = 0.12f),
    elevatedFill = Color(0xEB11141C),
    elevatedBorder = Color.White.copy(alpha = 0.16f),
    pillFill = Color(0xFF141720),
    pillActiveFill = Color.White.copy(alpha = 0.12f),
    pillActiveBorder = Color.White.copy(alpha = 0.24f),
    badgeFill = Color.White.copy(alpha = 0.07f),
    badgeBorder = Color.White.copy(alpha = 0.15f),
    divider = Color.White.copy(alpha = 0.08f),
    accentIce = Color(0xFF93C5FD),
    progressTrack = Color.White.copy(alpha = 0.14f),
    progressFill = Color(0xFF93C5FD),
    ctaFill = Color(0xFFF0F3FA),
    ctaContent = Color(0xFF000000),
    coverPlaceholderFill = Color(0xFF12151D),
    coverRim = Color.White.copy(alpha = 0.12f),
)

/** Morning Mist / Warm Paper — soft luminous frosted glass palette with zero dark-brick leakage. */
val WarmPaperGlassPalette = InkGlassPalette(
    isDark = false,
    backdropBase = Color(0xFFF5F4F0),
    backdropGlowTopEnd = Color(0xFFDCE6FA).copy(alpha = 0.34f),
    backdropGlowBottomStart = Color(0xFFEBE4D6).copy(alpha = 0.30f),
    cardFill = Color.White.copy(alpha = 0.80f),
    cardBorder = Color(0xFF161A26).copy(alpha = 0.09f),
    elevatedFill = Color(0xF0FFFFFF),
    elevatedBorder = Color(0xFF161A26).copy(alpha = 0.11f),
    pillFill = Color.White.copy(alpha = 0.86f),
    pillActiveFill = Color(0xFF1D4ED8).copy(alpha = 0.12f),
    pillActiveBorder = Color(0xFF1D4ED8).copy(alpha = 0.30f),
    badgeFill = Color(0xFF161A26).copy(alpha = 0.055f),
    badgeBorder = Color(0xFF161A26).copy(alpha = 0.10f),
    divider = Color(0xFF161A26).copy(alpha = 0.07f),
    accentIce = Color(0xFF1D4ED8),
    progressTrack = Color(0xFF161A26).copy(alpha = 0.10f),
    progressFill = Color(0xFF1D4ED8),
    ctaFill = Color(0xFF141822),
    ctaContent = Color(0xFFFFFFFF),
    coverPlaceholderFill = Color(0xFFE9E6DE),
    coverRim = Color(0xFF161A26).copy(alpha = 0.08f),
)

val LocalInkGlass = staticCompositionLocalOf { NocturneGlassPalette }

/**
 * Tracks whether an ancestor already painted [InkBackdrop] so nested screens inside a shared
 * tab host never double-draw opaque backdrops or cause dark shadow flashes during crossfades.
 */
val LocalHasBackdrop = staticCompositionLocalOf { false }

/**
 * Full-screen atmospheric backdrop shared by every top-level and secondary screen.
 * Drawn once at the root in [drawBehind]; nested calls pass through transparently.
 */
@Composable
fun InkBackdrop(
    modifier: Modifier = Modifier,
    forceDraw: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!forceDraw && LocalHasBackdrop.current) {
        Box(modifier = modifier, content = content)
        return
    }
    val glass = LocalInkGlass.current
    CompositionLocalProvider(LocalHasBackdrop provides true) {
        Box(
            modifier = modifier.drawBehind {
                drawRect(glass.backdropBase)
                if (glass.backdropGlowTopEnd != Color.Transparent) {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(glass.backdropGlowTopEnd, Color.Transparent),
                            center = Offset(size.width * 0.85f, size.height * 0.14f),
                            radius = size.maxDimension * 0.95f,
                        ),
                    )
                }
                if (glass.backdropGlowBottomStart != Color.Transparent) {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(glass.backdropGlowBottomStart, Color.Transparent),
                            center = Offset(size.width * 0.15f, size.height * 0.86f),
                            radius = size.maxDimension * 0.85f,
                        ),
                    )
                }
            },
            content = content,
        )
    }
}

/**
 * Canonical frosted glass container with `1dp` luminous rim border.
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(InkRadius.Card),
    elevated: Boolean = false,
    selected: Boolean = false,
    content: @Composable () -> Unit,
) {
    val glass = LocalInkGlass.current
    val fill = when {
        selected -> glass.pillActiveFill
        elevated -> glass.elevatedFill
        else -> glass.cardFill
    }
    val borderColor = when {
        selected -> glass.pillActiveBorder
        elevated -> glass.elevatedBorder
        else -> glass.cardBorder
    }
    Surface(
        modifier = modifier.clip(shape),
        shape = shape,
        color = fill,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(InkDefaults.HairlineWidth, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        content = content,
    )
}

/**
 * Grouped glass card for Settings, More hub, Server list, and Forms.
 */
@Composable
fun GlassGroupCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(vertical = 4.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    GlassSurface(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(contentPadding), content = content)
    }
}

/** Subtle inset hairline divider between rows inside a [GlassGroupCard]. */
@Composable
fun GlassDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = 0.dp,
) {
    val glass = LocalInkGlass.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = startIndent)
            .height(InkDefaults.HairlineWidth)
            .background(glass.divider),
    )
}

/**
 * Signature squircle glass icon button (`46×46dp` visual inside `48dp` touch floor),
 * used across top bars and expandable glass action strips.
 */
@Suppress("LongMethod")
@Composable
fun GlassIconButton(
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    showBadge: Boolean = false,
    content: @Composable () -> Unit,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.93f else 1f,
        animationSpec = Motion.press(),
        label = "iconBtnScale",
    )
    val bg by animateColorAsState(
        targetValue = when {
            active || pressed -> glass.pillActiveFill
            else -> glass.pillFill
        },
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "iconBtnBg",
    )
    val border by animateColorAsState(
        targetValue = if (active || pressed) glass.pillActiveBorder else glass.cardBorder,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "iconBtnBorder",
    )
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        active -> glass.accentIce
        else -> MaterialTheme.colorScheme.onBackground
    }
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = A11y.MinTouchTarget, minHeight = A11y.MinTouchTarget)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .background(bg)
            .border(InkDefaults.HairlineWidth, border, shape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides tint) {
            content()
        }
        if (showBadge) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(7.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(glass.accentIce),
            )
        }
    }
}

/**
 * Circular glass icon badge (`40dp`) used in grouped settings, More hub, and remote server rows.
 */
@Composable
fun GlassCircleBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    size: Dp = 40.dp,
) {
    val glass = LocalInkGlass.current
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(glass.badgeFill)
            .border(InkDefaults.HairlineWidth, glass.badgeBorder, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * Sleek rounded progress bar (`4dp` default) with luminous ice-blue fill and zero M3 stop-dot gap.
 */
@Composable
fun GlassProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 4.dp,
) {
    val glass = LocalInkGlass.current
    val clamped = progress.coerceIn(0f, 1f)
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(glass.progressTrack),
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .height(height)
                    .clip(shape)
                    .background(glass.progressFill),
            )
        }
    }
}

/**
 * Editorial section header with optional leading icon, tabular count, fading hairline rule,
 * and optional trailing action.
 */
@Composable
fun GlassSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    icon: ImageVector? = null,
    showRule: Boolean = false,
    trailing: @Composable (() -> Unit)? = null,
) {
    val glass = LocalInkGlass.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count != null) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelLarge.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (showRule) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(InkDefaults.HairlineWidth)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(glass.cardBorder, Color.Transparent),
                        ),
                    ),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        trailing?.invoke()
    }
}

/**
 * High-contrast primary CTA pill (e.g. empty-state "Browse library", primary confirmation).
 */
@Composable
fun GlassPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val glass = LocalInkGlass.current
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(InkRadius.Control),
        colors = ButtonDefaults.buttonColors(
            containerColor = glass.ctaFill,
            contentColor = glass.ctaContent,
            disabledContainerColor = glass.cardFill,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
        modifier = modifier.defaultMinSize(minHeight = A11y.MinTouchTarget),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Single-row glass segmented switcher with a single sliding glass indicator.
 * Uses draw-only `translationX` + color transitions and zero unclipped ripples.
 */
@Suppress("LongMethod")
@Composable
fun <T> GlassSegmentedBar(
    options: List<T>,
    selected: T,
    labelOf: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    scrollPosition: (() -> Float)? = null,
) {
    if (options.isEmpty()) return
    val glass = LocalInkGlass.current
    val haptics = rememberHaptics()
    val containerShape = RoundedCornerShape(InkRadius.Control)
    val itemShape = RoundedCornerShape(10.dp)
    val selectedIndex = options.indexOf(selected).coerceAtLeast(0)
    val animatedIndex by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMediumLow),
        label = "segSlide",
    )
    var innerWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(containerShape)
            .background(glass.cardFill)
            .border(InkDefaults.HairlineWidth, glass.cardBorder, containerShape)
            .padding(4.dp)
            .onSizeChanged { innerWidthPx = it.width },
    ) {
        if (innerWidthPx > 0) {
            val slotPx = innerWidthPx.toFloat() / options.size
            val slotDp = with(density) { slotPx.toDp() }
            val maxIndex = options.lastIndex.toFloat().coerceAtLeast(0f)
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(slotDp)
                    .graphicsLayer {
                        val pos = (scrollPosition?.invoke() ?: animatedIndex).coerceIn(0f, maxIndex)
                        translationX = pos * slotPx
                    }
                    .clip(itemShape)
                    .background(glass.pillActiveFill)
                    .border(InkDefaults.HairlineWidth, glass.pillActiveBorder, itemShape),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxSize()
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                val interactionSource = remember { MutableInteractionSource() }
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) glass.accentIce else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
                    label = "segText",
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .selectable(
                            selected = isSelected,
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.Tab,
                        ) {
                            if (!isSelected) haptics.select()
                            onSelect(option)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = labelOf(option),
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Smoothly animated frosted glass choice pill used in bottom sheets and filter rows.
 */
@Composable
fun GlassChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(if (pressed) 0.96f else 1f, Motion.press(), label = "pillScale")
    val bg by animateColorAsState(
        targetValue = if (selected) glass.pillActiveFill else glass.pillFill,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "pillBg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) glass.pillActiveBorder else glass.cardBorder,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "pillBorder",
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) glass.accentIce else MaterialTheme.colorScheme.onSurface,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "pillText",
    )
    Surface(
        shape = shape,
        color = bg,
        border = BorderStroke(InkDefaults.HairlineWidth, border),
        modifier = modifier
            .heightIn(min = 42.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .semantics { this.selected = selected }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            trailing?.invoke()
        }
    }
}

/**
 * Smoothly animated frosted glass choice tile (icon + label) used in layout switchers.
 */
@Suppress("LongMethod")
@Composable
fun GlassChoiceTile(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(if (pressed) 0.96f else 1f, Motion.press(), label = "tileScale")
    val bg by animateColorAsState(
        targetValue = if (selected) glass.pillActiveFill else glass.pillFill,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "tileBg",
    )
    val border by animateColorAsState(
        targetValue = if (selected) glass.pillActiveBorder else glass.cardBorder,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "tileBorder",
    )
    val contentTint by animateColorAsState(
        targetValue = if (selected) glass.accentIce else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "tileTint",
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) glass.accentIce else MaterialTheme.colorScheme.onSurface,
        animationSpec = tween(durationMillis = Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "tileText",
    )
    Surface(
        shape = shape,
        color = bg,
        border = BorderStroke(InkDefaults.HairlineWidth, border),
        modifier = modifier
            .heightIn(min = 60.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .semantics { this.selected = selected }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentTint,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Thumb-friendly frosted glass bottom sheet shared by Shelf options and SMB directory options.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassBottomSheet(
    onDismissRequest: () -> Unit,
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val glass = LocalInkGlass.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = glass.elevatedFill,
        contentColor = MaterialTheme.colorScheme.onSurface,
        scrimColor = Color.Black.copy(alpha = if (glass.isDark) 0.42f else 0.24f),
        shape = RoundedCornerShape(topStart = InkRadius.Dock, topEnd = InkRadius.Dock),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(glass.cardBorder),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            GlassDivider()
            content()
        }
    }
}
