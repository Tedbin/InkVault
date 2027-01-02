@file:Suppress("TooManyFunctions", "LongMethod", "LongParameterList", "MagicNumber", "CyclomaticComplexMethod")

package com.inkvault.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.inkvault.core.ui.GlassChoicePill
import com.inkvault.core.ui.GlassCircleBadge
import com.inkvault.core.ui.GlassSectionHeader
import com.inkvault.core.ui.GlassSurface
import com.inkvault.core.ui.InkRadius
import com.inkvault.core.ui.LocalInkGlass
import com.inkvault.core.ui.tabular

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 60 * MINUTE_MS
private const val DAY_MS = 24 * HOUR_MS

/**
 * Remote-First Home experience (v4):
 * 1. Continue Reading (in-progress books only; hidden when empty).
 * 2. Starred Remote Folders (bounded quick entry with per-folder unread counts + "All" view).
 * 3. Remote New Arrivals ("未读上新" — ONLY newly added files detected recursively under baselined
 *    starred folders, with zero baseline noise and automatic removal once read).
 *
 * Local shelf artifacts (Collections / All Books / Local Folder prompts) are intentionally absent.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteHomePane(
    state: LibraryUiState,
    landscape: Boolean,
    onOpenBook: (String) -> Unit,
    onSeeHistory: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit,
    onOpenAllFavorites: () -> Unit,
    onRefreshUpdates: () -> Unit,
    onSelectArrivalFolder: (String?) -> Unit,
    onDismissArrival: (serverId: String, path: String) -> Unit,
    onDismissAllArrivals: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val columns = if (landscape) 3 else 2
    val pullState = rememberPullToRefreshState()
    var manualPullRefreshing by remember { mutableStateOf(false) }
    LaunchedEffect(state.unreadSync.refreshing) {
        if (!state.unreadSync.refreshing) manualPullRefreshing = false
    }
    val query = state.query.trim().lowercase()
    val continueReading = remember(state.allBooks, state.showContinueReading) {
        if (state.showContinueReading) state.allBooks.continueReadingBooks() else emptyList()
    }
    val favoriteBooks = remember(state.allBooks) { state.allBooks.filter { it.isFavorite } }
    val mergedFolders = remember(state.pinnedFolders, state.favoriteFolders) {
        mergeQuickFolders(state.pinnedFolders, state.favoriteFolders)
    }
    val hasWatchedFolders = mergedFolders.isNotEmpty()
    val unreadCountsByFolder = remember(state.remoteArrivals) {
        state.remoteArrivals.groupingBy { it.folderKey }.eachCount()
    }
    val folderFilters = remember(state.remoteArrivals) {
        state.remoteArrivals
            .groupBy { it.folderKey }
            .map { (key, list) -> Triple(key, list.first().folderLabel, list.size) }
            .sortedByDescending { it.third }
    }
    val filteredArrivals = remember(state.remoteArrivals, state.selectedArrivalFolderKey, query) {
        state.remoteArrivals.filter { item ->
            val folderMatch = state.selectedArrivalFolderKey == null ||
                item.folderKey == state.selectedArrivalFolderKey
            val queryMatch = query.isEmpty() ||
                item.displayName.lowercase().contains(query) ||
                item.folderLabel.lowercase().contains(query)
            folderMatch && queryMatch
        }
    }
    val searchHistoryMatches = remember(state.allBooks, query) {
        if (query.isEmpty()) {
            emptyList()
        } else {
            state.allBooks.filter { book ->
                book.displayName.lowercase().contains(query) ||
                    book.originalFilename.lowercase().contains(query)
            }
        }
    }
    val padding = PaddingValues(
        start = Space.Edge,
        end = Space.Edge,
        top = Space.Gap,
        bottom = Space.Gap + LocalFloatingBarClearance.current,
    )

    val rowContext = remember(columns, onOpenBook) {
        RowContext(
            selectionActive = false,
            onOpen = { book -> onOpenBook(book.path) },
            onToggleSelection = {},
            columns = columns,
        )
    }

    PullToRefreshBox(
        isRefreshing = manualPullRefreshing && state.unreadSync.refreshing,
        onRefresh = {
            manualPullRefreshing = true
            onRefreshUpdates()
        },
        state = pullState,
        modifier = modifier.fillMaxSize(),
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            contentPadding = padding,
            horizontalArrangement = Arrangement.spacedBy(Space.Row),
            verticalArrangement = Arrangement.spacedBy(Space.Row),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (query.isEmpty()) {
                if (continueReading.isNotEmpty()) {
                    item(key = "continue", span = { GridItemSpan(maxLineSpan) }) {
                        ContinueReadingStrip(
                            books = continueReading,
                            context = rowContext,
                            onSeeAll = onSeeHistory,
                        )
                    }
                }
                if (hasWatchedFolders || favoriteBooks.isNotEmpty()) {
                    item(key = "favorites", span = { GridItemSpan(maxLineSpan) }) {
                        HomeFavoritesSection(
                            pinnedFolders = if (state.showPinnedFolders) state.pinnedFolders else emptyList(),
                            favoriteFolders = state.favoriteFolders,
                            favoriteBooks = favoriteBooks,
                            unreadCountsByFolder = unreadCountsByFolder,
                            onOpenFolder = onOpenRemoteFolder,
                            onOpenBook = { book -> onOpenBook(book.path) },
                            onOpenAllFavorites = onOpenAllFavorites,
                        )
                    }
                }
            }

            item(key = "arrivals_header", span = { GridItemSpan(maxLineSpan) }) {
                NewArrivalsSectionHeader(
                    totalCount = filteredArrivals.size,
                    refreshing = state.unreadSync.refreshing,
                    offlineError = state.unreadSync.offlineError,
                    onMarkAllRead = onDismissAllArrivals,
                    onRetry = onRefreshUpdates,
                )
            }

            if (query.isEmpty() && folderFilters.size > 1) {
                item(key = "arrivals_folder_chips", span = { GridItemSpan(maxLineSpan) }) {
                    ArrivalFolderFilterRow(
                        totalCount = state.remoteArrivals.size,
                        folders = folderFilters,
                        selectedKey = state.selectedArrivalFolderKey,
                        onSelect = onSelectArrivalFolder,
                    )
                }
            }

            if (filteredArrivals.isNotEmpty()) {
                items(
                    items = filteredArrivals,
                    key = { "arrival:${it.serverId}:${it.path}" },
                ) { arrival ->
                    RemoteArrivalCard(
                        arrival = arrival,
                        onOpen = { onOpenBook(arrival.readerUri) },
                        onOpenFolder = { onOpenRemoteFolder(arrival.serverId, arrival.folderPath) },
                        onDismiss = { onDismissArrival(arrival.serverId, arrival.path) },
                    )
                }
            } else if (query.isEmpty()) {
                item(key = "arrivals_empty", span = { GridItemSpan(maxLineSpan) }) {
                    if (!hasWatchedFolders) {
                        NoWatchedFoldersCard(onBrowseServers = onOpenRemote)
                    } else {
                        CaughtUpCard(
                            refreshing = state.unreadSync.refreshing,
                            onCheckNow = onRefreshUpdates,
                        )
                    }
                }
            }

            if (query.isNotEmpty() && searchHistoryMatches.isNotEmpty()) {
                item(key = "search_books_header", span = { GridItemSpan(maxLineSpan) }) {
                    GlassSectionHeader(title = stringResource(R.string.library_history_title))
                }
                items(
                    items = searchHistoryMatches,
                    key = { "search_book:${it.path}" },
                    span = { GridItemSpan(maxLineSpan) },
                ) { book ->
                    RecentBookRow(
                        book = book,
                        isSelected = false,
                        context = rowContext,
                    )
                }
            }
        }
    }
}

@Composable
private fun NewArrivalsSectionHeader(
    totalCount: Int,
    refreshing: Boolean,
    offlineError: Boolean,
    onMarkAllRead: () -> Unit,
    onRetry: () -> Unit,
) {
    val glass = LocalInkGlass.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GlassSectionHeader(
            title = stringResource(R.string.library_unread_updates_title),
            count = if (totalCount > 0) totalCount else null,
            trailing = {
                when {
                    refreshing -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = glass.accentIce,
                        )
                        Text(
                            text = stringResource(R.string.library_unread_checking),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    totalCount > 0 -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onMarkAllRead)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DoneAll,
                            contentDescription = null,
                            tint = glass.accentIce,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.library_unread_mark_all_read),
                            style = MaterialTheme.typography.labelMedium,
                            color = glass.accentIce,
                        )
                    }
                }
            },
        )
        if (offlineError) {
            GlassSurface(
                shape = RoundedCornerShape(InkRadius.Control),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onRetry),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.library_unread_offline),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ArrivalFolderFilterRow(
    totalCount: Int,
    folders: List<Triple<String, String, Int>>,
    selectedKey: String?,
    onSelect: (String?) -> Unit,
) {
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "all") {
            GlassChoicePill(
                label = stringResource(
                    R.string.library_source_filter_count,
                    stringResource(R.string.library_unread_all_folders),
                    totalCount,
                ),
                selected = selectedKey == null,
                onClick = { onSelect(null) },
            )
        }
        items(folders, key = { it.first }) { (key, label, count) ->
            GlassChoicePill(
                label = stringResource(R.string.library_source_filter_count, label, count),
                selected = selectedKey == key,
                onClick = { onSelect(key) },
            )
        }
    }
}

@Composable
private fun RemoteArrivalCard(
    arrival: RemoteArrivalUi,
    onOpen: () -> Unit,
    onOpenFolder: () -> Unit,
    onDismiss: () -> Unit,
) {
    val glass = LocalInkGlass.current
    val cardShape = RoundedCornerShape(InkRadius.Card)
    val coverShape = RoundedCornerShape(InkRadius.Poster)
    var menuOpen by remember { mutableStateOf(false) }

    GlassSurface(
        shape = cardShape,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen),
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f)
                    .clip(coverShape),
            ) {
                BookCover(
                    book = arrival.toCoverBook(),
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(CircleShape)
                        .background(glass.accentIce)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.library_unread_badge_new),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp),
                ) {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.45f)),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = stringResource(R.string.library_unread_item_more),
                            tint = Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.library_unread_dismiss)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Outlined.CheckCircle,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onDismiss()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.library_unread_open_folder)) },
                            leadingIcon = {
                                Icon(
                                    Icons.Outlined.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onOpenFolder()
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = arrival.displayName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            val timeLabel = formatDiscoveredRelativeTime(arrival.discoveredAtMs)
            Text(
                text = stringResource(R.string.library_unread_discovered_fmt, arrival.folderLabel, timeLabel),
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun NoWatchedFoldersCard(onBrowseServers: () -> Unit) {
    val glass = LocalInkGlass.current
    GlassSurface(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassCircleBadge(icon = Icons.Outlined.FolderOpen, tint = glass.accentIce)
            Text(
                text = stringResource(R.string.library_unread_empty_no_folders_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.library_unread_empty_no_folders_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = onBrowseServers,
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text(stringResource(R.string.library_unread_empty_no_folders_action))
            }
        }
    }
}

@Composable
private fun CaughtUpCard(
    refreshing: Boolean,
    onCheckNow: () -> Unit,
) {
    val glass = LocalInkGlass.current
    GlassSurface(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlassCircleBadge(icon = Icons.Outlined.NotificationsNone, tint = glass.accentIce)
            Text(
                text = stringResource(R.string.library_unread_empty_caught_up_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.library_unread_empty_caught_up_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(2.dp))
            OutlinedButton(
                onClick = onCheckNow,
                enabled = !refreshing,
                modifier = Modifier.heightIn(min = 42.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.size(6.dp))
                Text(stringResource(R.string.library_unread_empty_caught_up_action))
            }
        }
    }
}

private fun RemoteArrivalUi.toCoverBook(): LibraryBookUi = LibraryBookUi(
    path = readerUri,
    displayName = displayName,
    originalFilename = path.substringAfterLast('/'),
    series = null,
    sizeBytes = sizeBytes,
    lastModified = discoveredAtMs,
    addedAt = discoveredAtMs,
    pageCount = null,
    currentPage = null,
    isFavorite = false,
    format = format,
    showCover = true,
    sourceType = SOURCE_TYPE_SMB,
    serverId = serverId,
    serverLabel = serverLabel,
)

@Composable
private fun formatDiscoveredRelativeTime(discoveredAtMs: Long): String {
    val diff = (System.currentTimeMillis() - discoveredAtMs).coerceAtLeast(0L)
    return when {
        diff < MINUTE_MS -> stringResource(R.string.library_time_just_now)
        diff < HOUR_MS -> stringResource(R.string.library_time_minutes_ago, (diff / MINUTE_MS).toInt())
        diff < DAY_MS -> stringResource(R.string.library_time_hours_ago, (diff / HOUR_MS).toInt())
        else -> stringResource(R.string.library_unread_time_days_ago, (diff / DAY_MS).toInt().coerceAtLeast(1))
    }
}
