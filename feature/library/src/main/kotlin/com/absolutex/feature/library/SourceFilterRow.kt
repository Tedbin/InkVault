package com.absolutex.feature.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.absolutex.core.ui.A11y
import com.absolutex.core.ui.AbsxSignalDot
import com.absolutex.core.ui.AbsxSignalKind
import com.absolutex.core.ui.Ink
import com.absolutex.core.ui.rememberHaptics
import com.absolutex.core.ui.tabular

/**
 * Horizontal source filter chips for the unified hybrid library (`All` / `Local` / mounted NAS /
 * `Offline ready`). Styled to Ink Editorial OLED v2 with `>= 48dp` touch height, `1dp Hairline`
 * borders, restrained semantic signal dots, and tabular counts (`tnum`).
 */
@Composable
internal fun SourceFilterRow(
    state: LibraryUiState,
    onSelect: (LibrarySourceFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val chips = remember(state.allBooks, state.nasFilters) {
        buildList {
            add(LibrarySourceFilter.All)
            add(LibrarySourceFilter.Local)
            addAll(state.nasFilters)
            add(LibrarySourceFilter.OfflineReady)
        }
    }
    val counts = remember(state.allBooks, chips) {
        chips.associateWith { filter -> state.allBooks.count { it.matchesSource(filter) } }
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
            val shape = RoundedCornerShape(999.dp)
            Surface(
                modifier = Modifier
                    .heightIn(min = A11y.MinTouchTarget)
                    .clip(shape)
                    .semantics { selected = active }
                    .clickable(role = Role.Tab) {
                        if (!active) haptics.select()
                        onSelect(filter)
                    },
                shape = shape,
                color = if (active) Ink.PanelHigh else Ink.Panel,
                border = BorderStroke(1.dp, if (active) Ink.Accent.copy(alpha = 0.45f) else Ink.Hairline),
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
                        color = if (active) Ink.Paper else Ink.PaperDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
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
