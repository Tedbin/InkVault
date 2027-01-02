@file:Suppress("TooManyFunctions", "LongMethod")

package com.inkvault.feature.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.scan.SortKey
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.GlassBottomSheet
import com.inkvault.core.ui.GlassChoicePill
import com.inkvault.core.ui.GlassChoiceTile
import com.inkvault.core.ui.GlassIconButton
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.Motion
import com.inkvault.core.ui.rememberHaptics

/** Glass search field integrated cleanly into the top bar when search is active. */
@Composable
internal fun LibrarySearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    TextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = {
            Text(stringResource(R.string.library_search_hint), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = {
            AnimatedVisibility(query.isNotEmpty(), enter = fadeIn(Motion.enter()), exit = fadeOut(Motion.exit())) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.library_search_clear))
                }
            }
        },
        shape = shape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = glass.pillFill,
            unfocusedContainerColor = glass.pillFill,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            focusedTextColor = MaterialTheme.colorScheme.onSurface,
            unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
            cursorColor = glass.accentIce,
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SearchHeight)
            .border(InkDefaults.HairlineWidth, glass.cardBorder, shape),
    )
}

/**
 * Thumb-friendly frosted glass bottom sheet replacing the leftward-expanding icon row.
 * Exposes labelled Reading Status filter, Sort key + direction, Layout picker, and Grid column stepper.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryOptionsSheet(
    state: LibraryUiState,
    actions: LibraryActions,
    landscape: Boolean,
    onDismiss: () -> Unit,
) {
    val haptics = rememberHaptics()
    GlassBottomSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.library_options_title),
    ) {
        SheetSectionLabel(stringResource(R.string.library_options_status))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ReadStatusFilter.entries.forEach { option ->
                val active = state.readStatusFilter == option
                GlassChoicePill(
                    label = option.label(),
                    selected = active,
                    onClick = {
                        if (!active) haptics.select()
                        actions.onReadStatusFilterChange(option)
                    },
                )
            }
        }

        SheetSectionLabel(stringResource(R.string.library_options_sort))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SortKey.entries.forEach { key ->
                val active = state.sort.key == key
                GlassChoicePill(
                    label = key.label(),
                    selected = active,
                    trailing = if (active) { { SortArrow(state.sort.ascending) } } else null,
                    onClick = {
                        haptics.select()
                        actions.onSortChange(key)
                    },
                )
            }
        }

        SheetSectionLabel(stringResource(R.string.library_options_layout))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BrowseLayout.entries.forEach { option ->
                val active = state.layout == option
                GlassChoiceTile(
                    icon = option.icon(),
                    label = option.label(),
                    selected = active,
                    onClick = {
                        if (!active) haptics.select()
                        actions.onLayoutChange(option)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (state.layout == BrowseLayout.GRID) {
            GridColumnControl(
                grid = state.grid,
                landscape = landscape,
                onColumns = actions.onGridColumns,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SheetSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ReadStatusFilter.label(): String = when (this) {
    ReadStatusFilter.ALL -> stringResource(R.string.library_filter_all)
    ReadStatusFilter.UNREAD -> stringResource(R.string.library_filter_unread)
    ReadStatusFilter.READING -> stringResource(R.string.library_filter_reading)
    ReadStatusFilter.FINISHED -> stringResource(R.string.library_filter_finished)
}

/** The direction arrow turns rather than swapping, so the flip is visible. */
@Composable
private fun SortArrow(ascending: Boolean) {
    val turn by animateFloatAsState(if (ascending) 0f else HALF_TURN, Motion.enter(), label = "sort")
    val direction = if (ascending) {
        stringResource(R.string.library_sort_ascending)
    } else {
        stringResource(R.string.library_sort_descending)
    }
    Icon(
        Icons.Outlined.ArrowUpward,
        contentDescription = direction,
        tint = LocalInkGlass.current.accentIce,
        modifier = Modifier.size(SortArrowSize).rotate(turn),
    )
}

private fun BrowseLayout.icon(): ImageVector = when (this) {
    BrowseLayout.SIMPLE_LIST -> Icons.AutoMirrored.Outlined.ViewList
    BrowseLayout.DETAILED_LIST -> Icons.Outlined.ViewAgenda
    BrowseLayout.GRID -> Icons.Outlined.GridView
}

@Composable
private fun SortKey.label(): String = when (this) {
    SortKey.NAME -> stringResource(R.string.library_sort_name)
    SortKey.SIZE -> stringResource(R.string.library_sort_size)
    SortKey.DATE -> stringResource(R.string.library_sort_date)
    SortKey.LAST_READ -> stringResource(R.string.library_sort_last_read)
    SortKey.PROGRESS -> stringResource(R.string.library_sort_progress)
    SortKey.PAGE_COUNT -> stringResource(R.string.library_sort_page_count)
}

@Composable
private fun BrowseLayout.label(): String = when (this) {
    BrowseLayout.SIMPLE_LIST -> stringResource(R.string.library_layout_simple)
    BrowseLayout.DETAILED_LIST -> stringResource(R.string.library_layout_detailed)
    BrowseLayout.GRID -> stringResource(R.string.library_layout_grid)
}

/** Column stepper, shown only for the grid and only for the orientation on screen (§5.1). */
@Composable
internal fun GridColumnControl(
    grid: GridSpec,
    landscape: Boolean,
    onColumns: (Boolean, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val columns = grid.columnsFor(landscape)
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.Row, Alignment.CenterHorizontally),
    ) {
        GlassIconButton(
            onClick = { onColumns(landscape, columns - 1) },
            enabled = columns > GridSpec.MIN_COLUMNS,
            contentDescription = stringResource(R.string.library_grid_fewer),
        ) { Icon(Icons.Outlined.Remove, contentDescription = null) }
        Text(
            stringResource(R.string.library_grid_columns, columns),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        GlassIconButton(
            onClick = { onColumns(landscape, columns + 1) },
            enabled = columns < GridSpec.MAX_COLUMNS,
            contentDescription = stringResource(R.string.library_grid_more),
        ) { Icon(Icons.Outlined.Add, contentDescription = null) }
    }
}

private val SearchHeight = 52.dp
private val SortArrowSize = 16.dp
private const val HALF_TURN = 180f
