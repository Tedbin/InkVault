package com.inkvault.feature.library

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.AbsxSignalDot
import com.inkvault.core.ui.AbsxSignalKind
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.Motion
import com.inkvault.core.ui.rememberHaptics
import com.inkvault.core.ui.tabular

private val ChipMaxWidth = 140.dp

/**
 * Horizontal source filter chips for the unified hybrid library (`All` / `Local` / mounted NAS /
 * `Offline ready`). Counts strictly bind to the active tab's [LibraryUiState.sectionBooks] dataset
 * and constrain each chip width with single-line ellipsis so long server labels never clip off-screen.
 */
@Composable
internal fun SourceFilterRow(
    state: LibraryUiState,
    onSelect: (LibrarySourceFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scopedBooks = state.sectionBooks
    val chips = remember(scopedBooks, state.nasFilters, state.sourceFilter) {
        buildList {
            add(LibrarySourceFilter.All)
            val hasLocal = scopedBooks.any { it.matchesSource(LibrarySourceFilter.Local) }
            if (hasLocal || state.sourceFilter == LibrarySourceFilter.Local) {
                add(LibrarySourceFilter.Local)
            }
            addAll(state.nasFilters)
            if (state.sourceFilter is LibrarySourceFilter.Nas && state.sourceFilter !in state.nasFilters) {
                add(state.sourceFilter)
            }
            val hasOffline = scopedBooks.any { it.matchesSource(LibrarySourceFilter.OfflineReady) }
            if (hasOffline || state.sourceFilter == LibrarySourceFilter.OfflineReady) {
                add(LibrarySourceFilter.OfflineReady)
            }
        }
    }
    val counts = remember(scopedBooks, chips) {
        chips.associateWith { filter -> scopedBooks.count { it.matchesSource(filter) } }
    }
    val haptics = rememberHaptics()
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = Space.Edge, vertical = Space.Tight),
        horizontalArrangement = Arrangement.spacedBy(Space.Gap),
    ) {
        items(chips, key = { it.chipKey() }) { filter ->
            val active = state.sourceFilter == filter
            val label = filter.chipLabel()
            val count = counts[filter] ?: 0
            val signal = filter.chipSignal()
            SourceFilterChip(
                label = label,
                count = count,
                signal = signal,
                active = active,
                onClick = {
                    if (!active) haptics.select()
                    onSelect(filter)
                },
            )
        }
    }
}

@Composable
private fun SourceFilterChip(
    label: String,
    count: Int,
    signal: AbsxSignalKind?,
    active: Boolean,
    onClick: () -> Unit,
) {
    val glass = LocalInkGlass.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(InkRadius.Control)
    val bg by animateColorAsState(
        targetValue = if (active) glass.pillActiveFill else glass.pillFill,
        animationSpec = tween(Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "sourceChipBg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (active) glass.pillActiveBorder else glass.cardBorder,
        animationSpec = tween(Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "sourceChipBorder",
    )
    val textColor by animateColorAsState(
        targetValue = if (active) glass.accentIce else colors.onSurfaceVariant,
        animationSpec = tween(Motion.CHROME_MS, easing = Motion.Emphasized),
        label = "sourceChipText",
    )
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        modifier = Modifier
            .heightIn(min = A11y.MinTouchTarget)
            .widthIn(max = ChipMaxWidth)
            .clip(shape)
            .semantics { selected = active }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            ),
        shape = shape,
        color = bg,
        border = BorderStroke(InkDefaults.HairlineWidth, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (signal != null) {
                AbsxSignalDot(kind = signal)
            }
            Text(
                text = stringResource(R.string.library_source_filter_count, label, count),
                style = MaterialTheme.typography.labelLarge.tabular(),
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun LibrarySourceFilter.chipKey(): String = when (this) {
    LibrarySourceFilter.All -> "all"
    LibrarySourceFilter.Local -> "local"
    is LibrarySourceFilter.Nas -> "nas:$serverId"
    LibrarySourceFilter.OfflineReady -> "offline_ready"
}

@Composable
private fun LibrarySourceFilter.chipLabel(): String = when (this) {
    LibrarySourceFilter.All -> stringResource(R.string.library_source_all)
    LibrarySourceFilter.Local -> stringResource(R.string.library_source_local)
    is LibrarySourceFilter.Nas -> label.ifBlank { stringResource(R.string.library_source_nas_default) }
    LibrarySourceFilter.OfflineReady -> stringResource(R.string.library_source_offline_ready)
}

private fun LibrarySourceFilter.chipSignal(): AbsxSignalKind? = when (this) {
    LibrarySourceFilter.All, LibrarySourceFilter.Local -> null
    is LibrarySourceFilter.Nas -> AbsxSignalKind.ONLINE
    LibrarySourceFilter.OfflineReady -> AbsxSignalKind.OFFLINE_READY
}

/** Accessible label describing a book's SMB / offline signal dot. */
@Composable
internal fun LibraryBookUi.signalDescription(): String? = when (sourceSignal()) {
    AbsxSignalKind.OFFLINE_READY -> stringResource(R.string.library_signal_offline_ready)
    AbsxSignalKind.CACHING -> stringResource(R.string.library_signal_downloading)
    AbsxSignalKind.ONLINE -> stringResource(R.string.library_signal_smb)
    AbsxSignalKind.WARNING, AbsxSignalKind.ALARM, null -> null
}

/** Short source tag shown inside the hero carousel subtitle. */
@Composable
internal fun LibraryBookUi.shortSourceLabel(): String = when {
    offlineStatus.equals(OFFLINE_STATUS_READY, ignoreCase = true) -> stringResource(R.string.library_source_label_offline)
    sourceType.equals(SOURCE_TYPE_SMB, ignoreCase = true) -> stringResource(R.string.library_source_label_smb)
    else -> stringResource(R.string.library_source_label_local)
}
