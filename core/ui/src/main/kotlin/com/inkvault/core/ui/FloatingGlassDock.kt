@file:Suppress("MagicNumber", "MatchingDeclarationName")

package com.inkvault.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One top-level destination in [FloatingGlassDock]. */
@Immutable
data class DockDestination(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val selectedIcon: ImageVector = icon,
)

/**
 * Floating translucent glass bottom navigation dock with a single liquid sliding glass indicator.
 *
 * All tab-switch animations execute strictly on the draw/compositor layer ([graphicsLayer]
 * `translationX` + press scale + [animateColorAsState]) with zero layout re-measurement and
 * zero unclipped rectangular press ripples for silky 120 Hz feedback.
 */
@Suppress("LongMethod")
@Composable
fun FloatingGlassDock(
    items: List<DockDestination>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val glass = LocalInkGlass.current
    val haptics = rememberHaptics()
    val dockShape = RoundedCornerShape(InkRadius.Dock)
    val compactDock = items.size <= COMPACT_DOCK_THRESHOLD
    val selectedIndex = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val animatedIndex by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = spring(
            dampingRatio = 0.86f,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "dockSlideIndex",
    )
    var rowWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val pillWidthPx = with(density) { ActivePillWidth.toPx() }
    val pillShape = RoundedCornerShape(16.dp)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = DockHorizontalMargin, vertical = DockBottomMargin),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = glass.elevatedFill,
            shape = dockShape,
            border = BorderStroke(InkDefaults.HairlineWidth, glass.elevatedBorder),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier
                .widthIn(max = if (compactDock) CompactDockMaxWidth else StandardDockMaxWidth)
                .fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(DockHeight)
                    .padding(horizontal = 8.dp)
                    .onSizeChanged { rowWidthPx = it.width },
            ) {
                if (rowWidthPx > 0) {
                    val slotWidthPx = rowWidthPx.toFloat() / items.size
                    val indicatorOffsetPx = animatedIndex * slotWidthPx + (slotWidthPx - pillWidthPx) / 2f
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .graphicsLayer { translationX = indicatorOffsetPx }
                            .size(width = ActivePillWidth, height = ActivePillHeight)
                            .clip(pillShape)
                            .background(glass.pillActiveFill)
                            .border(InkDefaults.HairlineWidth, glass.pillActiveBorder, pillShape),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .selectableGroup(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items.forEach { item ->
                        val selected = item.id == selectedId
                        DockTabItem(
                            item = item,
                            selected = selected,
                            onClick = {
                                if (!selected) haptics.select()
                                onSelect(item.id)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DockTabItem(
    item: DockDestination,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val glass = LocalInkGlass.current
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = Motion.press(),
        label = "dockPressScale",
    )
    val iconTint by animateColorAsState(
        targetValue = if (selected) glass.accentIce else colors.onSurfaceVariant,
        animationSpec = tween(durationMillis = Motion.MEDIUM_MS, easing = Motion.Emphasized),
        label = "dockIconTint",
    )
    Box(
        modifier = modifier
            .height(DockHeight)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .semantics { contentDescription = item.label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (selected) item.selectedIcon else item.icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier
                .size(DockIconSize)
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                },
        )
    }
}

private val DockHeight = 62.dp
private val DockHorizontalMargin = 16.dp
private val DockBottomMargin = 12.dp
private val ActivePillWidth = 64.dp
private val ActivePillHeight = 46.dp
private val DockIconSize = 24.dp
private val CompactDockMaxWidth = 264.dp
private val StandardDockMaxWidth = 340.dp
private const val COMPACT_DOCK_THRESHOLD = 3

/** Bottom list clearance required so scrollable content rests cleanly above [FloatingGlassDock]. */
val FloatingGlassDockClearance: Dp = DockHeight + DockBottomMargin * 2 + 12.dp
