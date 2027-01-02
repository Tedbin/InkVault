@file:Suppress("MagicNumber", "LongMethod", "CyclomaticComplexMethod")

package com.inkvault.core.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One segment of a hierarchical directory path rendered by [SmartBreadcrumbBar]. */
@Immutable
data class BreadcrumbItem(
    val label: String,
    val path: String,
)

/** Computed visible vs collapsed breadcrumb layout that always preserves root and current folder. */
internal data class BreadcrumbLayoutPlan(
    val leadingRoot: BreadcrumbItem,
    val collapsed: List<BreadcrumbItem>,
    val trailing: List<BreadcrumbItem>,
)

/**
 * Computes which segments fit into [availablePx]:
 * - If all segments fit, [BreadcrumbLayoutPlan.collapsed] is empty.
 * - Otherwise, always pins [items.first()] (root) and [items.last()] (current directory),
 *   greedily keeps immediate parents from the right while space allows, and folds the rest
 *   into [BreadcrumbLayoutPlan.collapsed] behind the clickable `···` pill.
 */
internal fun computeBreadcrumbLayout(
    items: List<BreadcrumbItem>,
    itemWidthsPx: List<Int>,
    chevronWidthPx: Int,
    ellipsisWidthPx: Int,
    availablePx: Int,
    minCurrentWidthPx: Int,
): BreadcrumbLayoutPlan {
    require(items.isNotEmpty() && items.size == itemWidthsPx.size)
    val totalAll = itemWidthsPx.sum() + chevronWidthPx * (items.size - 1)
    return when {
        items.size == 1 -> BreadcrumbLayoutPlan(items.first(), emptyList(), emptyList())
        totalAll <= availablePx || items.size == 2 ->
            BreadcrumbLayoutPlan(items.first(), emptyList(), items.drop(1))
        else -> {
            val rootWidth = itemWidthsPx.first()
            val currentWidth = maxOf(itemWidthsPx.last(), minCurrentWidthPx)
            var used = rootWidth + chevronWidthPx + ellipsisWidthPx + chevronWidthPx + currentWidth
            var firstTrailingIndex = items.lastIndex
            for (idx in items.lastIndex - 1 downTo 1) {
                val needed = itemWidthsPx[idx] + chevronWidthPx
                if (used + needed <= availablePx) {
                    used += needed
                    firstTrailingIndex = idx
                } else {
                    break
                }
            }
            if (firstTrailingIndex <= 1) {
                BreadcrumbLayoutPlan(items.first(), emptyList(), items.drop(1))
            } else {
                BreadcrumbLayoutPlan(
                    leadingRoot = items.first(),
                    collapsed = items.subList(1, firstTrailingIndex),
                    trailing = items.subList(firstTrailingIndex, items.size),
                )
            }
        }
    }
}

/**
 * Open-source-grade middle-ellipsized breadcrumb bar (Material Files / VS Code / Nautilus style):
 * - Always keeps Root (first) and Current Directory (last) visible regardless of depth.
 * - Folds overflowing middle ancestors into a clickable `···` glass pill that opens a jump menu.
 */
@Composable
fun SmartBreadcrumbBar(
    items: List<BreadcrumbItem>,
    ellipsisContentDescription: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    menuItemLeadingIcon: (@Composable () -> Unit)? = null,
) {
    if (items.isEmpty()) return
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val chipTextStyle = MaterialTheme.typography.labelLarge
    var menuExpanded by remember(items) { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            val availablePx = with(density) { maxWidth.roundToPx() }
            val chipExtraPx = with(density) { 24.dp.roundToPx() }
            val maxRootPx = with(density) { 108.dp.roundToPx() }
            val chevronPx = with(density) { 20.dp.roundToPx() }
            val ellipsisPx = with(density) { 44.dp.roundToPx() }
            val minCurrentPx = with(density) { 112.dp.roundToPx() }

            val measuredWidths = remember(items, chipTextStyle, availablePx) {
                items.mapIndexed { idx, item ->
                    val textW = textMeasurer.measure(text = item.label, style = chipTextStyle, maxLines = 1).size.width
                    val raw = textW + chipExtraPx
                    if (idx == 0 && items.size > 2) raw.coerceAtMost(maxRootPx) else raw
                }
            }
            val plan = remember(items, measuredWidths, availablePx) {
                computeBreadcrumbLayout(
                    items = items,
                    itemWidthsPx = measuredWidths,
                    chevronWidthPx = chevronPx,
                    ellipsisWidthPx = ellipsisPx,
                    availablePx = availablePx,
                    minCurrentWidthPx = minCurrentPx,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = A11y.MinTouchTarget),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val rootOnly = plan.trailing.isEmpty() && plan.collapsed.isEmpty()
                BreadcrumbChip(
                    label = plan.leadingRoot.label,
                    active = rootOnly,
                    onClick = if (rootOnly) null else { { onSelect(plan.leadingRoot.path) } },
                    modifier = if (rootOnly) Modifier.weight(1f, fill = false) else Modifier.widthIn(max = 108.dp),
                )

                if (plan.collapsed.isNotEmpty()) {
                    BreadcrumbChevron()
                    Box {
                        BreadcrumbEllipsisPill(
                            contentDescription = ellipsisContentDescription,
                            onClick = { menuExpanded = true },
                        )
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            plan.collapsed.forEach { ancestor ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = ancestor.label,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    leadingIcon = menuItemLeadingIcon,
                                    onClick = {
                                        menuExpanded = false
                                        onSelect(ancestor.path)
                                    },
                                )
                            }
                        }
                    }
                }

                plan.trailing.forEachIndexed { idx, crumb ->
                    val isLast = idx == plan.trailing.lastIndex
                    BreadcrumbChevron()
                    BreadcrumbChip(
                        label = crumb.label,
                        active = isLast,
                        onClick = if (isLast) null else { { onSelect(crumb.path) } },
                        modifier = if (isLast) Modifier.weight(1f, fill = false) else Modifier.widthIn(max = 112.dp),
                    )
                }
            }
        }
        GlassDivider()
    }
}

@Composable
private fun BreadcrumbChip(
    label: String,
    active: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, Motion.press(), label = "crumbScale")
    val bg by animateColorAsState(
        targetValue = when {
            active -> glass.pillActiveFill
            pressed -> glass.pillFill
            else -> Color.Transparent
        },
        animationSpec = tween(Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "crumbBg",
    )
    val textColor by animateColorAsState(
        targetValue = if (active) glass.accentIce else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "crumbText",
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = A11y.MinTouchTarget)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        role = Role.Button,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            ),
    ) {
        Surface(
            shape = shape,
            color = bg,
            border = if (active) BorderStroke(InkDefaults.HairlineWidth, glass.pillActiveBorder) else null,
            modifier = Modifier
                .heightIn(min = 34.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BreadcrumbEllipsisPill(
    contentDescription: String,
    onClick: () -> Unit,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.94f else 1f, Motion.press(), label = "ellipsisScale")
    val bg by animateColorAsState(
        targetValue = if (pressed) glass.pillActiveFill else glass.pillFill,
        animationSpec = tween(Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "ellipsisBg",
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = A11y.MinTouchTarget)
            .widthIn(min = 40.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { this.contentDescription = contentDescription },
    ) {
        Surface(
            shape = shape,
            color = bg,
            border = BorderStroke(InkDefaults.HairlineWidth, glass.cardBorder),
            modifier = Modifier
                .heightIn(min = 32.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(horizontal = 10.dp),
            ) {
                // i18n-ignore: symbolic middle-ellipsis glyph for collapsed breadcrumb segments
                Text(
                    text = "···",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun BreadcrumbChevron() {
    // i18n-ignore: symbolic breadcrumb path separator
    Text(
        text = "›",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        modifier = Modifier.padding(horizontal = 2.dp),
    )
}
