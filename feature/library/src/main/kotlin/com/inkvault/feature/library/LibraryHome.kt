package com.inkvault.feature.library

import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.filled.Description
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign

/**
 * The words for a notice.
 *
 * An exhaustive `when`, so adding a notice is a compile error here rather than a message that
 * silently cannot be shown — and the plurals live in resources, which the ViewModel could not
 * reach. Every one of these was a hard-coded English sentence built next to the data.
 */
@Composable
internal fun LibraryNotice.text(): String = when (this) {
    is LibraryNotice.BatchApplied -> batchText(count, skipped)
    is LibraryNotice.BatchUnsupported -> unsupportedText(reason)
    LibraryNotice.BatchFailed, LibraryNotice.LoadFailed -> stringResource(R.string.library_error_generic)
}

/**
 * Three shapes, because "nothing changed" and "four of five changed" need different sentences —
 * and the plural of the *skipped* count is what a plural resource is for.
 */
@Composable
private fun batchText(count: Int, skipped: Int): String = when {
    count == 0 && skipped > 0 -> pluralStringResource(R.plurals.library_batch_none, skipped, skipped)
    skipped > 0 ->
        pluralStringResource(R.plurals.library_batch_partly, skipped, count, skipped)
    else -> pluralStringResource(R.plurals.library_batch_applied, count, count)
}

@Composable
private fun unsupportedText(reason: UnsupportedReason): String = when (reason) {
    UnsupportedReason.FAVOURITES_STORE_MISSING -> stringResource(R.string.library_unsupported_favourites)
    UnsupportedReason.DELETE_NOT_IMPLEMENTED -> stringResource(R.string.library_unsupported_delete)
}

/**
 * Shown when the library could not be read at all.
 *
 * §5.1's empty states and a failure are different claims: the rows on screen being wrong is not
 * the same as there being nothing to show, and the previous shape reported a database failure as
 * an empty library.
 */
@Composable
internal fun LibraryErrorState(notice: LibraryNotice, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(Space.Edge),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.Row, Alignment.CenterVertically),
    ) {
        Text(
            stringResource(R.string.library_error_title),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(notice.text(), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
    }
}

/**
 * What the screen shows instead of a list.
 *
 * §5.1 is explicit that a fresh install must say what to do next. Each state offers what would
 * actually change it: no folder, add one or open a file; nothing found or unreadable, rescan or add
 * another; empty Documents or empty Local filter, add a local folder or open a file directly.
 */
@Composable
internal fun LibraryEmptyState(
    reason: LibraryEmptyReason,
    section: HomeSection,
    query: String,
    onAddLocation: () -> Unit,
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
    onOpenRemote: () -> Unit = {},
    sourceFilter: LibrarySourceFilter = LibrarySourceFilter.All,
    modifier: Modifier = Modifier,
) {
    if (reason == LibraryEmptyReason.NONE) return
    Column(
        modifier = modifier.fillMaxSize().padding(Space.Edge),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.Row, Alignment.CenterVertically),
    ) {
        if (reason == LibraryEmptyReason.SCANNING) {
            CircularProgressIndicator()
        } else {
            Icon(
                section.icon(selected = false),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(EmptyIconSize),
            )
        }
        Text(
            emptyTitle(reason),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Text(
            emptyBody(reason, section, query),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        EmptyActions(
            reason = reason,
            section = section,
            sourceFilter = sourceFilter,
            onAddLocation = onAddLocation,
            onOpenRemote = onOpenRemote,
            onOpenFile = onOpenFile,
            onRescan = onRescan,
        )
    }
}

@Composable
private fun emptyTitle(reason: LibraryEmptyReason): String = when (reason) {
    LibraryEmptyReason.NO_LOCATIONS -> stringResource(R.string.library_empty_no_locations_title)
    LibraryEmptyReason.SCANNING -> stringResource(R.string.library_empty_scanning_title)
    LibraryEmptyReason.SCAN_FAILED -> stringResource(R.string.library_empty_scan_failed_title)
    LibraryEmptyReason.LIBRARY_EMPTY -> stringResource(R.string.library_empty_library_title)
    LibraryEmptyReason.NO_SEARCH_MATCHES -> stringResource(R.string.library_empty_search_title)
    LibraryEmptyReason.SECTION_EMPTY, LibraryEmptyReason.NONE ->
        stringResource(R.string.library_empty_section_title)
}

@Composable
private fun emptyBody(reason: LibraryEmptyReason, section: HomeSection, query: String): String =
    when (reason) {
        LibraryEmptyReason.NO_LOCATIONS -> stringResource(R.string.library_empty_no_locations_body)
        LibraryEmptyReason.SCANNING -> stringResource(R.string.library_empty_scanning_body)
        LibraryEmptyReason.SCAN_FAILED -> stringResource(R.string.library_empty_scan_failed_body)
        LibraryEmptyReason.LIBRARY_EMPTY -> stringResource(R.string.library_empty_library_body)
        LibraryEmptyReason.NO_SEARCH_MATCHES -> stringResource(R.string.library_empty_search_body, query)
        LibraryEmptyReason.SECTION_EMPTY, LibraryEmptyReason.NONE -> sectionEmptyBody(section)
    }

@Composable
private fun sectionEmptyBody(section: HomeSection): String = when (section) {
    HomeSection.COMICS -> stringResource(R.string.library_empty_comics_body)
    HomeSection.DOCUMENTS -> stringResource(R.string.library_empty_documents_body)
    HomeSection.RECENT -> stringResource(R.string.library_empty_recent_body)
    HomeSection.FAVORITES -> stringResource(R.string.library_empty_favorites_body)
}

@Composable
internal fun HomeSection.label(): String = when (this) {
    HomeSection.COMICS -> stringResource(R.string.library_section_comics)
    HomeSection.DOCUMENTS -> stringResource(R.string.library_section_documents)
    HomeSection.RECENT -> stringResource(R.string.library_section_recent)
    HomeSection.FAVORITES -> stringResource(R.string.library_section_favorites)
}

/** A tab's icon: filled when it is the current section, outlined otherwise, as Material does. */
internal fun HomeSection.icon(selected: Boolean): ImageVector = when (this) {
    HomeSection.COMICS -> if (selected) Icons.Filled.AutoStories else Icons.Outlined.AutoStories
    HomeSection.DOCUMENTS -> if (selected) Icons.Filled.Description else Icons.Outlined.Description
    HomeSection.RECENT -> if (selected) Icons.Filled.History else Icons.Outlined.History
    HomeSection.FAVORITES -> if (selected) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder
}

private val EmptyIconSize = 64.dp
