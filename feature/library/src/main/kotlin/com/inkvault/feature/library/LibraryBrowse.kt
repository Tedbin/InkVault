@file:Suppress("TooManyFunctions")

package com.inkvault.feature.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.AbsxSignalDot
import com.inkvault.core.ui.Ink
import com.inkvault.core.ui.rememberHaptics
import com.inkvault.core.ui.tabular

private val ThumbWidth = 64.dp
private val SmallThumbWidth = 36.dp

/** Minimum visible library size before showing the Continue Reading strip above the grid. */
internal const val CONTINUE_STRIP_MIN_LIBRARY_SIZE = 5

private const val SCRIM_ALPHA = 0.55f

/** What a row needs to render and report itself, bundled so parameter lists stay short. */
internal data class RowContext(
    val selectionActive: Boolean,
    val onOpen: (LibraryBookUi) -> Unit,
    val onToggleSelection: (String) -> Unit,
    /** Grid columns in use: past a few, a card is too narrow for words and shows its cover alone. */
    val columns: Int = 2,
)

/** Whether the Continue Reading carousel should appear above the Comics grid. */
internal fun shouldShowContinueStrip(
    section: HomeSection,
    query: String,
    selectionActive: Boolean,
    visibleCount: Int,
    seriesOpened: Boolean,
    enabledInSettings: Boolean = true,
): Boolean = enabledInSettings &&
    section == HomeSection.COMICS &&
    query.isBlank() &&
    !selectionActive &&
    !seriesOpened &&
    visibleCount >= CONTINUE_STRIP_MIN_LIBRARY_SIZE

/**
 * The whole browse surface: one lazy container, whatever the layout.
 *
 * Recent uses compact horizontal list cards (2:3 cover thumbnail + metadata + progress + Continue
 * button) so 5-6 recently read titles fit comfortably on screen without oversized single-card bloat.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun LibraryPane(
    state: LibraryUiState,
    context: RowContext,
    landscape: Boolean,
    modifier: Modifier = Modifier,
    onSeeAll: () -> Unit = {},
    onOpenSeries: ((String) -> Unit)? = null,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
    onUnpinFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
    onRenamePinnedFolder: (serverId: String, path: String, newAlias: String) -> Unit = { _, _, _ -> },
    onToggleMountPinnedFolder: (serverId: String, path: String, label: String) -> Unit = { _, _, _ -> },
    onRemoveFavoriteFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
) {
    val books = if (state.section == HomeSection.FAVORITES &&
        state.favoriteTypeFilter == FavoriteTypeFilter.REMOTE_FOLDERS
    ) {
        emptyList()
    } else {
        state.visibleBooks
    }
    val favoriteFolders = if (state.section == HomeSection.FAVORITES &&
        state.query.isBlank() &&
        state.favoriteTypeFilter != FavoriteTypeFilter.BOOKS
    ) {
        state.favoriteFolders
    } else {
        emptyList()
    }
    val showPinnedStrip = state.showPinnedFolders &&
        state.section == HomeSection.COMICS &&
        state.query.isBlank() &&
        !state.selectionActive &&
        onOpenSeries != null &&
        state.pinnedFolders.isNotEmpty()
    val browsingComics = state.section == HomeSection.COMICS && state.query.isBlank() && onOpenSeries != null
    val showContinue = shouldShowContinueStrip(
        section = state.section,
        query = state.query,
        selectionActive = state.selectionActive,
        visibleCount = books.size,
        seriesOpened = onOpenSeries == null,
        enabledInSettings = state.showContinueReading,
    )
    val continueReading = if (showContinue) state.allBooks.continueReadingBooks() else emptyList()
    val padding = PaddingValues(
        start = Space.Edge,
        end = Space.Edge,
        top = Space.Gap,
        bottom = Space.Gap + LocalFloatingBarClearance.current,
    )
    if (state.section == HomeSection.RECENT && state.query.isBlank()) {
        val groups = books.groupByRecency(startOfTodayMillis())
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(Space.Gap),
        ) {
            groups.forEach { group ->
                item(key = "recency_${group.bucket.name}") {
                    RecencyGroupHeader(group.bucket)
                }
                items(group.books, key = { it.path }) { book ->
                    RecentBookRow(book, book.path in state.selected, context)
                }
            }
        }
    } else if (state.layout == BrowseLayout.GRID) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(state.grid.columnsFor(landscape)),
            modifier = modifier.fillMaxSize(),
            contentPadding = padding,
            horizontalArrangement = Arrangement.spacedBy(Space.Row),
            verticalArrangement = Arrangement.spacedBy(Space.Row),
        ) {
            // Series stack on the Comics tab while browsing; a search or an open series lists issues.
            val entries = if (browsingComics) {
                books.stacked()
            } else {
                books.map { ShelfEntry.One(it) }
            }
            if (showPinnedStrip) {
                item(key = "pinned_folders", span = { GridItemSpan(maxLineSpan) }) {
                    PinnedFoldersStrip(
                        folders = state.pinnedFolders,
                        onOpenFolder = onOpenRemoteFolder,
                        onUnpin = onUnpinFolder,
                        onRename = onRenamePinnedFolder,
                        onToggleMount = onToggleMountPinnedFolder,
                    )
                }
            }
            if (favoriteFolders.isNotEmpty()) {
                items(
                    items = favoriteFolders,
                    key = { "fav_folder:${it.serverId}:${it.path}" },
                    span = { GridItemSpan(maxLineSpan) },
                ) { folder ->
                    FavoriteRemoteFolderRow(
                        folder = folder,
                        onOpen = { onOpenRemoteFolder(folder.serverId, folder.path) },
                        onRemove = { onRemoveFavoriteFolder(folder.serverId, folder.path) },
                    )
                }
            }
            gridContent(state, entries, context, continueReading, onSeeAll, onOpenSeries ?: {})
        }
    } else {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(Space.Gap),
        ) {
            if (showPinnedStrip) {
                item(key = "pinned_folders") {
                    PinnedFoldersStrip(
                        folders = state.pinnedFolders,
                        onOpenFolder = onOpenRemoteFolder,
                        onUnpin = onUnpinFolder,
                        onRename = onRenamePinnedFolder,
                        onToggleMount = onToggleMountPinnedFolder,
                    )
                }
            }
            if (favoriteFolders.isNotEmpty()) {
                items(favoriteFolders, key = { "fav_folder:${it.serverId}:${it.path}" }) { folder ->
                    FavoriteRemoteFolderRow(
                        folder = folder,
                        onOpen = { onOpenRemoteFolder(folder.serverId, folder.path) },
                        onRemove = { onRemoveFavoriteFolder(folder.serverId, folder.path) },
                    )
                }
            }
            listContent(state, books, context, continueReading, onSeeAll)
        }
    }
}

private fun LazyGridScope.gridContent(
    state: LibraryUiState,
    entries: List<ShelfEntry>,
    context: RowContext,
    continueReading: List<LibraryBookUi>,
    onSeeAll: () -> Unit,
    onOpenSeries: (String) -> Unit,
) {
    if (continueReading.isNotEmpty()) {
        item(key = "continue_reading", span = { GridItemSpan(maxLineSpan) }) {
            ContinueReadingStrip(continueReading, context, onSeeAll, Modifier)
        }
    }
    items(entries, key = { it.key }) { entry ->
        when (entry) {
            is ShelfEntry.One -> CoverCard(entry.book, entry.book.path in state.selected, context, Modifier)
            is ShelfEntry.Stack -> SeriesCard(entry, onOpenSeries, Modifier)
        }
    }
}

private fun LazyListScope.listContent(
    state: LibraryUiState,
    books: List<LibraryBookUi>,
    context: RowContext,
    continueReading: List<LibraryBookUi>,
    onSeeAll: () -> Unit,
) {
    if (continueReading.isNotEmpty()) {
        item(key = "continue_reading") {
            ContinueReadingStrip(continueReading, context, onSeeAll, Modifier.fillMaxWidth())
        }
    }
    items(books, key = { it.path }) { book -> BookRow(state, book, context, Modifier) }
}

/**
 * The grid card: the cover large and rounded, then title, size, a format pill and the date — the
 * facts a shelf of files needs, in the order the eye wants them.
 */
@Composable
internal fun CoverCard(book: LibraryBookUi, isSelected: Boolean, context: RowContext, modifier: Modifier) {
    SelectableSurface(book, isSelected, context, modifier) {
        Column {
            Box {
                BookCover(book, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium)
                if (book.readState == ReadState.UNREAD) NewBadge(Modifier.align(Alignment.TopStart))
                book.sourceSignal()?.let { signal ->
                    Surface(
                        color = Ink.ScrimSolid,
                        shape = CircleShape,
                        border = BorderStroke(1.dp, Ink.Hairline),
                        modifier = Modifier.align(Alignment.TopEnd).padding(Space.Gap),
                    ) {
                        Box(Modifier.padding(5.dp)) {
                            AbsxSignalDot(kind = signal, description = book.signalDescription())
                        }
                    }
                }
                SelectedMark(isSelected)
            }
            book.progressFraction?.let { ReadingProgress(it, Modifier.padding(horizontal = Space.Gap)) }
            // A wall of covers past a few columns: a card that narrow wrapped its title a letter
            // to a line and stood its format pill on end. The cover (and its progress) is the card.
            if (context.columns < COVERS_ONLY_FROM) CardFooter(book, compact = context.columns >= COMPACT_FROM)
        }
    }
}

@Composable
private fun BookRow(state: LibraryUiState, book: LibraryBookUi, context: RowContext, modifier: Modifier) {
    val selected = book.path in state.selected
    SelectableSurface(book, selected, context, modifier.heightIn(min = A11y.MinTouchTarget)) {
        Row(
            modifier = Modifier.padding(Space.Row),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.Row),
        ) {
            val detailed = state.layout == BrowseLayout.DETAILED_LIST
            Box(Modifier.width(if (detailed) ThumbWidth else SmallThumbWidth)) {
                BookCover(book, Modifier.fillMaxWidth())
                SelectedMark(selected)
            }
            if (detailed) {
                DetailedBookContent(book, Modifier.weight(1f))
            } else {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.Gap),
                ) {
                    book.sourceSignal()?.let { signal ->
                        AbsxSignalDot(kind = signal, description = book.signalDescription())
                    }
                    Text(
                        book.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** Title, facts and progress (§5.1). The SAF document id is not a filename, so it is not shown. */
@Composable
private fun DetailedBookContent(book: LibraryBookUi, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Space.Tight)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.Gap),
        ) {
            book.sourceSignal()?.let { signal ->
                AbsxSignalDot(kind = signal, description = book.signalDescription())
            }
            Text(
                book.displayName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            stringResource(R.string.library_book_facts, book.pagesLabel(), book.sizeLabel()),
            style = MaterialTheme.typography.bodySmall.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FormatAndDate(book)
        book.progressFraction?.let { ReadingProgress(it) }
    }
}

@Composable
internal fun ReadingProgress(fraction: Float, modifier: Modifier = Modifier) {
    LinearProgressIndicator(
        progress = { fraction },
        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = modifier.fillMaxWidth().padding(top = Space.Tight),
    )
}

/**
 * A check over the art of a selected book; the card's label already says so aloud. Composed only
 * while selected — an AnimatedVisibility on every card cost its transition setup on every card of
 * every screen, which is most of what made the grid slow to come back after closing a book.
 */
@Composable
internal fun BoxScope.SelectedMark(selected: Boolean) {
    if (!selected) return
    Box(
        Modifier
            .matchParentSize()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = SCRIM_ALPHA)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
    }
}

/**
 * Tap and long-press behaviour shared by every card and row.
 *
 * Long-press starts selection; once it has started a plain tap toggles instead of opening. That
 * is the convention every file manager uses, and the only way to extend a selection without
 * hunting for a checkbox.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SelectableSurface(
    book: LibraryBookUi,
    isSelected: Boolean,
    context: RowContext,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val label = book.accessibilityLabel(isSelected, context.selectionActive)
    val haptics = rememberHaptics()
    val container = with(MaterialTheme.colorScheme) { if (isSelected) surfaceContainerHighest else surfaceContainerLow }
    Surface(
        color = container,
        shape = MaterialTheme.shapes.large,
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .combinedClickable(
                onClick = {
                    if (context.selectionActive) context.onToggleSelection(book.path) else context.onOpen(book)
                },
                onLongClick = {
                    haptics.confirm()
                    context.onToggleSelection(book.path)
                },
            )
            // One spoken label per card: unlabelled, TalkBack reads six text nodes one swipe at a
            // time and never announces the selected state at all.
            .clearAndSetSemantics { contentDescription = label },
        content = content,
    )
}

/** A small solid tag on a comic that has never been opened. */
@Composable
private fun NewBadge(modifier: Modifier) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        modifier = modifier.padding(Space.Gap),
    ) {
        Text(
            stringResource(R.string.library_badge_new).uppercase(),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun RecencyGroupHeader(bucket: RecencyBucket) {
    val labelRes = when (bucket) {
        RecencyBucket.TODAY -> R.string.library_recency_today
        RecencyBucket.THIS_WEEK -> R.string.library_recency_this_week
        RecencyBucket.EARLIER -> R.string.library_recency_earlier
    }
    Text(
        text = stringResource(labelRes),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = Space.Tight, bottom = 2.dp),
    )
}
