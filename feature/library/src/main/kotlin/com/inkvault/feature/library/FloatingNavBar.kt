package com.inkvault.feature.library

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import com.inkvault.core.ui.Motion
import com.inkvault.core.ui.rememberHaptics

/**
 * Fixed-equal-width Material 3 bottom navigation bar (UI Spec §3.2 & Issue #20).
 *
 * Replaces the previous floating capsule that stacked `animateContentSize` with
 * `expandHorizontally`/`shrinkHorizontally` and triggered full-width re-measure on every frame
 * (`21.43%` janky frames). Every destination holds a constant `weight(1f)` slot with an
 * always-visible 11sp label and a fixed `56×32dp` pill indicator animated strictly on the
 * draw/compositor layer (color + scaleX/alpha), incurring zero relayout passes on tab switch.
 */
@Composable
internal fun FloatingNavBar(
    selected: HomeSection,
    onSelect: (HomeSection) -> Unit,
    modifier: Modifier = Modifier,
    onOpenRemote: () -> Unit = {},
) {
    val haptics = rememberHaptics()
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(BarContentHeight)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HomeSection.entries.forEach { section ->
                    val isSelected = section == selected
                    NavBarTab(
                        label = section.label(),
                        icon = section.icon(isSelected),
                        selected = isSelected,
                        onClick = {
                            if (!isSelected) haptics.select()
                            onSelect(section)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                NavBarTab(
                    label = stringResource(R.string.library_section_remote),
                    icon = Icons.Outlined.Cloud,
                    selected = false,
                    onClick = {
                        haptics.select()
                        onOpenRemote()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun NavBarTab(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colours = MaterialTheme.colorScheme
    val indicatorColor by animateColorAsState(
        targetValue = if (selected) colours.secondaryContainer else Color.Transparent,
        animationSpec = tween(durationMillis = Motion.TAB_CROSSFADE_MS),
        label = "navIndicatorColor",
    )
    val indicatorScale by animateFloatAsState(
        targetValue = if (selected) 1f else 0.72f,
        animationSpec = tween(durationMillis = Motion.TAB_CROSSFADE_MS),
        label = "navIndicatorScale",
    )
    val contentTint by animateColorAsState(
        targetValue = if (selected) colours.onSecondaryContainer else colours.onSurfaceVariant,
        animationSpec = tween(durationMillis = Motion.TAB_CROSSFADE_MS),
        label = "navTint",
    )
    val labelColor by animateColorAsState(
        targetValue = if (selected) colours.onSurface else colours.onSurfaceVariant,
        animationSpec = tween(durationMillis = Motion.TAB_CROSSFADE_MS),
        label = "navLabelColor",
    )
    Column(
        modifier = modifier
            .height(BarContentHeight)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .semantics { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        NavBarPill(
            icon = icon,
            selected = selected,
            indicatorScale = indicatorScale,
            indicatorColor = indicatorColor,
            contentTint = contentTint,
        )
        Text(
            text = label,
            color = labelColor,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


@Composable
private fun NavBarPill(
    icon: ImageVector,
    selected: Boolean,
    indicatorScale: Float,
    indicatorColor: Color,
    contentTint: Color,
) {
    Box(
        modifier = Modifier.size(width = PillWidth, height = PillHeight),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = PillWidth, height = PillHeight)
                .graphicsLayer {
                    scaleX = indicatorScale
                    alpha = if (selected) 1f else 0f
                }
                .clip(RoundedCornerShape(PillCorner))
                .background(indicatorColor),
        )
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentTint,
            modifier = Modifier.size(IconSize),
        )
    }
}

/** How far a list must pad its end to scroll clear of the bottom bar; zero without one. */
internal val LocalFloatingBarClearance = compositionLocalOf { 0.dp }

private val BarContentHeight = 64.dp
private val PillWidth = 56.dp
private val PillHeight = 32.dp
private val PillCorner = 16.dp
private val IconSize = 24.dp

/** The bottom bar's height above the system navigation bar, plus clearance margin. */
internal val FloatingBarClearance: Dp = BarContentHeight + 12.dp
