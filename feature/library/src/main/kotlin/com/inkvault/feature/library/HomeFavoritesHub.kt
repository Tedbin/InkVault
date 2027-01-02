@file:Suppress("TooManyFunctions", "LongMethod", "MagicNumber")

package com.inkvault.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.data.normalizeRemoteFolderPath
import com.inkvault.core.ui.A11y
import com.inkvault.core.ui.GlassCircleBadge
import com.inkvault.core.ui.GlassDivider
import com.inkvault.core.ui.GlassGroupCard
import com.inkvault.core.ui.GlassProgressBar
import com.inkvault.core.ui.GlassSectionHeader
import com.inkvault.core.ui.GlassSegmentedBar
import com.inkvault.core.ui.GlassSurface
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.tabular

private const val MAX_HOME_FAV_FOLDERS = 6
private const val MAX_HOME_FAV_BOOKS = 8
private val RAW_UUID_REGEX = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
)

internal data class QuickFolderShortcut(
    val serverId: String,
    val path: String,
    val displayName: String,
    val serverLabel: String,
    val isPinned: Boolean,
    val isFavorited: Boolean,
)

/** Merges pinned (priority 1) and favorited (priority 2) remote folders without duplicates. */
internal fun mergeQuickFolders(
    pinned: List<PinnedFolderUi>,
    favorited: List<FavoriteFolderUi>,
): List<QuickFolderShortcut> {
    val favKeys = favorited.map { "${it.serverId}:${it.path}" }.toSet()
    val seen = LinkedHashSet<String>()
    val result = mutableListOf<QuickFolderShortcut>()
    for (p in pinned) {
        val key = "${p.serverId}:${p.path}"
        if (seen.add(key)) {
            result += QuickFolderShortcut(
                serverId = p.serverId,
                path = p.path,
                displayName = p.displayName,
                serverLabel = p.serverLabel,
                isPinned = true,
                isFavorited = key in favKeys,
            )
        }
    }
    for (f in favorited) {
        val key = "${f.serverId}:${f.path}"
        if (seen.add(key)) {
            result += QuickFolderShortcut(
                serverId = f.serverId,
                path = f.path,
                displayName = f.displayName,
                serverLabel = f.serverLabel,
                isPinned = false,
                isFavorited = true,
            )
        }
    }
    return result
}

@Composable
private fun safeServerName(raw: String): String =
    raw.takeUnless { it.isBlank() || RAW_UUID_REGEX.matches(it.trim()) }
        ?: stringResource(R.string.library_source_nas_default)

/**
 * Home-layer bounded Favorites Hub:
 * - Zero footprint when user has no starred folders or books.
 * - Caps folders at [MAX_HOME_FAV_FOLDERS] and books at [MAX_HOME_FAV_BOOKS] with `+N` overflow
 *   tail cards so hundreds of favorites never push the shelf off-screen.
 */
@Composable
internal fun HomeFavoritesSection(
    pinnedFolders: List<PinnedFolderUi>,
    favoriteFolders: List<FavoriteFolderUi>,
    favoriteBooks: List<LibraryBookUi>,
    onOpenFolder: (serverId: String, path: String) -> Unit,
    onOpenBook: (LibraryBookUi) -> Unit,
    onOpenAllFavorites: () -> Unit,
    modifier: Modifier = Modifier,
    unreadCountsByFolder: Map<String, Int> = emptyMap(),
) {
    val folders = remember(pinnedFolders, favoriteFolders) { mergeQuickFolders(pinnedFolders, favoriteFolders) }
    val sortedBooks = remember(favoriteBooks) {
        favoriteBooks.sortedByDescending { it.lastReadAt ?: it.addedAt }
    }
    if (folders.isEmpty() && sortedBooks.isEmpty()) return

    val glass = LocalInkGlass.current
    Column(
        modifier = modifier.fillMaxWidth().padding(bottom = Space.Row),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GlassSectionHeader(
            title = stringResource(R.string.library_favorites_home_title),
            trailing = {
                Text(
                    text = stringResource(R.string.library_favorites_view_all),
                    style = MaterialTheme.typography.labelLarge,
                    color = glass.accentIce,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onOpenAllFavorites)
                        .padding(vertical = Space.Tight, horizontal = Space.Gap),
                )
            },
        )

        if (folders.isNotEmpty()) {
            val shownFolders = folders.take(MAX_HOME_FAV_FOLDERS)
            val overflowFolders = (folders.size - shownFolders.size).coerceAtLeast(0)
            EdgeToEdgeRow {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = Space.Edge),
                    horizontalArrangement = Arrangement.spacedBy(Space.Gap),
                ) {
                    items(shownFolders, key = { "${it.serverId}:${it.path}" }) { folder ->
                        val folderKey = "${folder.serverId}:${normalizeRemoteFolderPath(folder.path)}"
                        QuickFolderPill(
                            folder = folder,
                            unreadCount = unreadCountsByFolder[folderKey] ?: 0,
                            onClick = { onOpenFolder(folder.serverId, folder.path) },
                        )
                    }
                    if (overflowFolders > 0) {
                        item(key = "folders_overflow") {
                            OverflowTailPill(
                                label = stringResource(R.string.library_favorites_more_count, overflowFolders),
                                onClick = onOpenAllFavorites,
                            )
                        }
                    }
                }
            }
        }

        if (sortedBooks.isNotEmpty()) {
            val shownBooks = sortedBooks.take(MAX_HOME_FAV_BOOKS)
            val overflowBooks = (sortedBooks.size - shownBooks.size).coerceAtLeast(0)
            EdgeToEdgeRow {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = Space.Edge),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(shownBooks, key = { it.path }) { book ->
                        CompactFavoriteBookCard(
                            book = book,
                            onClick = { onOpenBook(book) },
                        )
                    }
                    if (overflowBooks > 0) {
                        item(key = "books_overflow") {
                            OverflowTailPill(
                                label = stringResource(R.string.library_favorites_more_count, overflowBooks),
                                onClick = onOpenAllFavorites,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EdgeToEdgeRow(content: @Composable () -> Unit) {
    Box(
        Modifier.layout { measurable, constraints ->
            val edge = Space.Edge.roundToPx()
            val placeable = measurable.measure(constraints.copy(maxWidth = constraints.maxWidth + edge * 2))
            layout(constraints.maxWidth, placeable.height) { placeable.place(-edge, 0) }
        },
    ) { content() }
}

@Composable
private fun QuickFolderPill(
    folder: QuickFolderShortcut,
    unreadCount: Int,
    onClick: () -> Unit,
) {
    val glass = LocalInkGlass.current
    val shape = RoundedCornerShape(InkRadius.Control)
    GlassSurface(
        shape = shape,
        modifier = Modifier
            .heightIn(min = 54.dp)
            .widthIn(min = 136.dp, max = 224.dp)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (folder.isPinned) Icons.Outlined.PushPin else Icons.Rounded.Folder,
                contentDescription = null,
                tint = glass.accentIce,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = folder.displayName,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = safeServerName(folder.serverLabel),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (unreadCount > 0) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(glass.pillActiveFill)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = if (unreadCount > 99) "99+" else "$unreadCount", // i18n-ignore: numeric badge
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        fontWeight = FontWeight.SemiBold,
                        color = glass.accentIce,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun OverflowTailPill(label: String, onClick: () -> Unit) {
    val glass = LocalInkGlass.current
    GlassSurface(
        shape = RoundedCornerShape(InkRadius.Control),
        modifier = Modifier
            .heightIn(min = 54.dp)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.tabular(),
                color = glass.accentIce,
                maxLines = 1,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = glass.accentIce,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun CompactFavoriteBookCard(
    book: LibraryBookUi,
    onClick: () -> Unit,
) {
    val coverShape = RoundedCornerShape(InkRadius.Poster)
    Column(
        modifier = Modifier
            .width(104.dp)
            .clip(coverShape)
            .clickable(role = Role.Button, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        BookCover(book, Modifier.fillMaxWidth(), shape = coverShape)
        book.progressFraction?.let { frac ->
            if (frac > 0f) GlassProgressBar(progress = frac, height = 3.dp)
        }
        Text(
            text = book.displayName,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Structured Full Favorites View designed to scale cleanly to dozens of starred folders and
 * hundreds of starred books:
 * - Segmented `All / Folders / Books` switcher with counts when both exist.
 * - Folders automatically grouped by server inside [GlassGroupCard]s.
 * - Books automatically stacked into collections when multiple issues share a series/folder.
 */
@Suppress("LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun FullFavoritesPane(
    pinnedFolders: List<PinnedFolderUi>,
    favoriteFolders: List<FavoriteFolderUi>,
    favoriteBooks: List<LibraryBookUi>,
    filter: FavoriteTypeFilter,
    onFilterChange: (FavoriteTypeFilter) -> Unit,
    query: String,
    context: RowContext,
    landscape: Boolean,
    grid: GridSpec,
    onOpenFolder: (serverId: String, path: String) -> Unit,
    onRemoveFavoriteFolder: (serverId: String, path: String) -> Unit,
    onUnpinFolder: (serverId: String, path: String) -> Unit,
    onOpenSeries: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val needle = query.trim().lowercase()
    val allFolders = remember(pinnedFolders, favoriteFolders, needle) {
        mergeQuickFolders(pinnedFolders, favoriteFolders).filter { f ->
            needle.isEmpty() ||
                f.displayName.lowercase().contains(needle) ||
                f.serverLabel.lowercase().contains(needle) ||
                f.path.lowercase().contains(needle)
        }
    }
    val allBooks = remember(favoriteBooks, needle) {
        favoriteBooks.filter { b ->
            needle.isEmpty() ||
                b.displayName.lowercase().contains(needle) ||
                (b.series?.lowercase()?.contains(needle) == true)
        }
    }
    val showFilterBar = allFolders.isNotEmpty() || allBooks.isNotEmpty()
    val padding = PaddingValues(
        start = Space.Edge,
        end = Space.Edge,
        top = Space.Gap,
        bottom = Space.Gap + LocalFloatingBarClearance.current,
    )
    val filterOptions = FavoriteTypeFilter.entries
    val initialPage = filterOptions.indexOf(filter).coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = initialPage) { filterOptions.size }
    val scope = rememberCoroutineScope()

    LaunchedEffect(filter) {
        val target = filterOptions.indexOf(filter).coerceAtLeast(0)
        if (pagerState.currentPage != target && !pagerState.isScrollInProgress) {
            pagerState.animateScrollToPage(target)
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val next = filterOptions.getOrNull(page) ?: return@collect
            if (next != filter) onFilterChange(next)
        }
    }

    val groupedFolders = remember(allFolders) {
        allFolders.groupBy { it.serverLabel }
    }
    val bookEntries = remember(allBooks) { allBooks.groupedIntoCollections() }

    Column(modifier = modifier.fillMaxSize()) {
        if (showFilterBar) {
            GlassSegmentedBar(
                options = filterOptions,
                selected = filterOptions[pagerState.currentPage],
                labelOf = { opt ->
                    when (opt) {
                        FavoriteTypeFilter.ALL -> stringResource(
                            R.string.library_source_filter_count,
                            stringResource(R.string.library_favorites_filter_all),
                            allFolders.size + allBooks.size,
                        )
                        FavoriteTypeFilter.REMOTE_FOLDERS -> stringResource(
                            R.string.library_source_filter_count,
                            stringResource(R.string.library_favorites_filter_folders),
                            allFolders.size,
                        )
                        FavoriteTypeFilter.BOOKS -> stringResource(
                            R.string.library_source_filter_count,
                            stringResource(R.string.library_favorites_filter_books),
                            allBooks.size,
                        )
                    }
                },
                onSelect = { chosen ->
                    val idx = filterOptions.indexOf(chosen).coerceAtLeast(0)
                    onFilterChange(chosen)
                    scope.launch { pagerState.animateScrollToPage(idx) }
                },
                scrollPosition = { pagerState.currentPage + pagerState.currentPageOffsetFraction },
                modifier = Modifier.padding(horizontal = Space.Edge, vertical = Space.Gap),
            )
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { page ->
            val pageFilter = filterOptions[page]
            val showFolders = pageFilter != FavoriteTypeFilter.BOOKS && allFolders.isNotEmpty()
            val showBooks = pageFilter != FavoriteTypeFilter.REMOTE_FOLDERS && allBooks.isNotEmpty()

            if (!showFolders && !showBooks) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.library_empty_favorites_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            } else if (showBooks) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(grid.columnsFor(landscape)),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = padding,
                    horizontalArrangement = Arrangement.spacedBy(Space.Row),
                    verticalArrangement = Arrangement.spacedBy(Space.Row),
                ) {
                    if (showFolders) {
                        groupedFolders.forEach { (rawServer, serverFolders) ->
                            item(key = "fav_srv_grp:$rawServer", span = { GridItemSpan(maxLineSpan) }) {
                                ServerGroupedFoldersCard(
                                    rawServerLabel = rawServer,
                                    folders = serverFolders,
                                    onOpenFolder = onOpenFolder,
                                    onRemoveFavorite = onRemoveFavoriteFolder,
                                    onUnpin = onUnpinFolder,
                                )
                            }
                        }
                    }
                    items(bookEntries, key = { it.key }) { entry ->
                        when (entry) {
                            is ShelfEntry.One -> CoverCard(entry.book, false, context, Modifier)
                            is ShelfEntry.Stack -> SeriesCard(entry, onOpenSeries, Modifier)
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = padding,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    groupedFolders.forEach { (rawServer, serverFolders) ->
                        item(key = "fav_srv_grp:$rawServer") {
                            ServerGroupedFoldersCard(
                                rawServerLabel = rawServer,
                                folders = serverFolders,
                                onOpenFolder = onOpenFolder,
                                onRemoveFavorite = onRemoveFavoriteFolder,
                                onUnpin = onUnpinFolder,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerGroupedFoldersCard(
    rawServerLabel: String,
    folders: List<QuickFolderShortcut>,
    onOpenFolder: (serverId: String, path: String) -> Unit,
    onRemoveFavorite: (serverId: String, path: String) -> Unit,
    onUnpin: (serverId: String, path: String) -> Unit,
) {
    val glass = LocalInkGlass.current
    val serverName = safeServerName(rawServerLabel)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GlassSectionHeader(
            title = serverName,
            count = folders.size,
            icon = Icons.Outlined.Cloud,
            showRule = true,
        )
        GlassGroupCard {
            folders.forEachIndexed { idx, folder ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable(role = Role.Button) { onOpenFolder(folder.serverId, folder.path) }
                        .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlassCircleBadge(
                        icon = if (folder.isPinned) Icons.Outlined.PushPin else Icons.Rounded.Folder,
                        tint = glass.accentIce,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = folder.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = folder.path,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = {
                            if (folder.isFavorited) onRemoveFavorite(folder.serverId, folder.path)
                            if (folder.isPinned) onUnpin(folder.serverId, folder.path)
                        },
                        modifier = Modifier.size(A11y.MinTouchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Favorite,
                            contentDescription = stringResource(R.string.library_favorites_remove_folder),
                            tint = glass.accentIce,
                        )
                    }
                }
                if (idx < folders.lastIndex) {
                    GlassDivider(startIndent = 66.dp)
                }
            }
        }
    }
}
