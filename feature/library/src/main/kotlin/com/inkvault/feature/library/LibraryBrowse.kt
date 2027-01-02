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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.size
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
import com.inkvault.core.ui.GlassProgressBar
import com.inkvault.core.ui.GlassSectionHeader
import com.inkvault.core.ui.GlassSegmentedBar
import com.inkvault.core.ui.GlassSurface
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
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
@Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
@Composable
internal fun LibraryPane(
    state: LibraryUiState,
    context: RowContext,
    landscape: Boolean,
    modifier: Modifier = Modifier,
    onSeeAll: () -> Unit = {},
    onOpenSeries: ((String) -> Unit)? = null,
    onOpenAllFavorites: () -> Unit = {},
    onShelfGroupModeChange: (ShelfGroupMode) -> Unit = {},
    onToggleFavoriteBook: ((String, Boolean) -> Unit)? = null,
    onMarkBookRead: ((String, Boolean) -> Unit)? = null,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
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
    val browsingComics = state.section == HomeSection.COMICS && state.query.isBlank() && onOpenSeries != null
    val showHomeFavorites = browsingComics && !state.selectionActive
    val showContinue = shouldShowContinueStrip(
        section = state.section,
        query = state.query,
        selectionActive = state.selectionActive,
        visibleCount = books.size,
        seriesOpened = onOpenSeries == null,
        enabledInSettings = state.showContinueReading,
    )
    val continueReading = if (showContinue) state.allBooks.continueReadingBooks() else emptyList()
    val favoriteBooks = if (showHomeFavorites) state.allBooks.filter { it.isFavorite } else emptyList()
    val shelfBooks = if (browsingComics) {
        when (state.shelfGroupMode) {
            ShelfGroupMode.UNREAD -> books.filter { it.readState == ReadState.UNREAD }
            ShelfGroupMode.COLLECTIONS, ShelfGroupMode.ALL -> books
        }
    } else {
        books
    }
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
                    RecencyGroupHeader(group.bucket, count = group.books.size)
                }
                items(group.books, key = { it.path }) { book ->
                    RecentBookRow(
                        book = book,
                        isSelected = book.path in state.selected,
                        context = context,
                        onToggleFavorite = onToggleFavoriteBook?.let { cb -> { cb(book.path, book.isFavorite) } },
                        onMarkFinished = onMarkBookRead?.let { cb -> { cb(book.path, true) } },
                        onRemoveFromHistory = onMarkBookRead?.let { cb -> { cb(book.path, false) } },
                    )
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
            val entries = when {
                browsingComics && state.shelfGroupMode == ShelfGroupMode.COLLECTIONS ->
                    shelfBooks.groupedIntoCollections()
                browsingComics -> shelfBooks.map { ShelfEntry.One(it) }
                else -> shelfBooks.map { ShelfEntry.One(it) }
            }
            if (continueReading.isNotEmpty()) {
                item(key = "continue_reading", span = { GridItemSpan(maxLineSpan) }) {
                    ContinueReadingStrip(continueReading, context, onSeeAll, Modifier)
                }
            }
            if (showHomeFavorites) {
                item(key = "home_favorites", span = { GridItemSpan(maxLineSpan) }) {
                    HomeFavoritesSection(
                        pinnedFolders = if (state.showPinnedFolders) state.pinnedFolders else emptyList(),
                        favoriteFolders = state.favoriteFolders,
                        favoriteBooks = favoriteBooks,
                        onOpenFolder = onOpenRemoteFolder,
                        onOpenBook = context.onOpen,
                        onOpenAllFavorites = onOpenAllFavorites,
                    )
                }
            }
            if (browsingComics && !state.selectionActive) {
                item(key = "shelf_mode_bar", span = { GridItemSpan(maxLineSpan) }) {
                    ShelfOrganizationHeader(
                        mode = state.shelfGroupMode,
                        onSelect = onShelfGroupModeChange,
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
            items(entries, key = { it.key }) { entry ->
                when (entry) {
                    is ShelfEntry.One -> CoverCard(entry.book, entry.book.path in state.selected, context, Modifier)
                    is ShelfEntry.Stack -> SeriesCard(entry, onOpenSeries ?: {}, Modifier)
                }
            }
        }
    } else {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(Space.Gap),
        ) {
            if (continueReading.isNotEmpty()) {
                item(key = "continue_reading") {
                    ContinueReadingStrip(continueReading, context, onSeeAll, Modifier.fillMaxWidth())
                }
            }
            if (showHomeFavorites) {
                item(key = "home_favorites") {
                    HomeFavoritesSection(
                        pinnedFolders = if (state.showPinnedFolders) state.pinnedFolders else emptyList(),
                        favoriteFolders = state.favoriteFolders,
                        favoriteBooks = favoriteBooks,
                        onOpenFolder = onOpenRemoteFolder,
                        onOpenBook = context.onOpen,
                        onOpenAllFavorites = onOpenAllFavorites,
                    )
                }
            }
            if (browsingComics && !state.selectionActive) {
                item(key = "shelf_mode_bar") {
                    ShelfOrganizationHeader(
                        mode = state.shelfGroupMode,
                        onSelect = onShelfGroupModeChange,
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
            items(shelfBooks, key = { it.path }) { book -> BookRow(state, book, context, Modifier) }
        }
    }
}

@Composable
private fun ShelfOrganizationHeader(
    mode: ShelfGroupMode,
    onSelect: (ShelfGroupMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GlassSectionHeader(title = stringResource(R.string.library_shelf_section_title))
        GlassSegmentedBar(
            options = ShelfGroupMode.entries,
            selected = mode,
            labelOf = { option ->
                when (option) {
                    ShelfGroupMode.COLLECTIONS -> stringResource(R.string.library_group_collections)
                    ShelfGroupMode.UNREAD -> stringResource(R.string.library_group_unread)
                    ShelfGroupMode.ALL -> stringResource(R.string.library_group_all)
                }
            },
            onSelect = onSelect,
        )
    }
}

/**
 * Poster-first grid card: borderless 10dp rounded 2:3 cover floating cleanly on the atmospheric
 * backdrop, sleek 3dp progress bar underneath, and lightweight caption below.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CoverCard(book: LibraryBookUi, isSelected: Boolean, context: RowContext, modifier: Modifier) {
    val glass = LocalInkGlass.current
    val haptics = rememberHaptics()
    val label = book.accessibilityLabel(isSelected, context.selectionActive)
    val coverShape = RoundedCornerShape(InkRadius.Poster)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(coverShape)
            .combinedClickable(
                onClick = {
                    if (context.selectionActive) context.onToggleSelection(book.path) else context.onOpen(book)
                },
                onLongClick = {
                    haptics.confirm()
                    context.onToggleSelection(book.path)
                },
            )
            .clearAndSetSemantics { contentDescription = label },
    ) {
        Box {
            BookCover(book, Modifier.fillMaxWidth(), shape = coverShape)
            if (book.readState == ReadState.UNREAD) {
                UnreadDotBadge(Modifier.align(Alignment.TopStart))
            }
            book.sourceSignal()?.let { signal ->
                Surface(
                    color = glass.elevatedFill,
                    shape = CircleShape,
                    border = BorderStroke(InkDefaults.HairlineWidth, glass.elevatedBorder),
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                ) {
                    Box(Modifier.padding(4.dp)) {
                        AbsxSignalDot(kind = signal, description = book.signalDescription())
                    }
                }
            }
            SelectedMark(isSelected)
        }
        book.progressFraction?.let { fraction ->
            if (fraction > 0f) {
                ReadingProgress(fraction, Modifier.padding(top = 6.dp))
            }
        }
        if (context.columns < COVERS_ONLY_FROM) {
            CardFooter(book, compact = context.columns >= COMPACT_FROM)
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
    GlassProgressBar(
        progress = fraction,
        height = 3.dp,
        modifier = modifier,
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
    val glass = LocalInkGlass.current
    Box(
        Modifier
            .matchParentSize()
            .clip(RoundedCornerShape(InkRadius.Poster))
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = SCRIM_ALPHA)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = glass.accentIce)
    }
}

/**
 * Tap and long-press behaviour shared by every list card and history row.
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
    val shape = RoundedCornerShape(InkRadius.Card)
    GlassSurface(
        shape = shape,
        selected = isSelected,
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(
                onClick = {
                    if (context.selectionActive) context.onToggleSelection(book.path) else context.onOpen(book)
                },
                onLongClick = {
                    haptics.confirm()
                    context.onToggleSelection(book.path)
                },
            )
            .clearAndSetSemantics { contentDescription = label },
        content = content,
    )
}

/** Restrained luminous unread dot inside a frosted ring, replacing the bulky NEW sticker. */
@Composable
private fun UnreadDotBadge(modifier: Modifier) {
    val glass = LocalInkGlass.current
    Surface(
        shape = CircleShape,
        color = glass.elevatedFill,
        border = BorderStroke(InkDefaults.HairlineWidth, glass.elevatedBorder),
        modifier = modifier.padding(6.dp),
    ) {
        Box(
            modifier = Modifier
                .padding(4.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(glass.accentIce),
        )
    }
}

@Composable
private fun RecencyGroupHeader(bucket: RecencyBucket, count: Int) {
    val labelRes = when (bucket) {
        RecencyBucket.TODAY -> R.string.library_recency_today
        RecencyBucket.THIS_WEEK -> R.string.library_recency_this_week
        RecencyBucket.EARLIER -> R.string.library_recency_earlier
    }
    GlassSectionHeader(
        title = stringResource(labelRes),
        count = count,
        icon = Icons.Outlined.CalendarToday,
        showRule = true,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
    )
}
