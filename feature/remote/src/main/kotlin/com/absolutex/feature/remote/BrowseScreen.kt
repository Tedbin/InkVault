package com.absolutex.feature.remote

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.absolutex.core.thumbnails.ThumbDecoder
import com.absolutex.core.thumbnails.ThumbRequest
import com.absolutex.source.NaturalOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private enum class BrowseSort { NAME_ASC, NAME_DESC, SIZE_DESC, SIZE_ASC }

/**
 * Folder browser modeled after Mihon / Kotatsu / Material Files:
 * interactive breadcrumb path bar, inline search, natural-order & size sorting,
 * grid/list mode switch, pull-to-refresh, format badges, and file sizes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowseScreen(
    viewModel: BrowseViewModel = hiltViewModel(),
    onOpenBook: (String) -> Unit = {},
    onBack: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val covers by viewModel.coversByPath.collectAsStateWithLifecycle()
    val upLabel = stringResource(R.string.remote_browse_up)

    var gridMode by rememberSaveable { mutableStateOf(true) }
    var sortMode by rememberSaveable { mutableStateOf(BrowseSort.NAME_ASC) }
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sortMenuOpen by remember { mutableStateOf(false) }

    val currentPath = when (val s = state) {
        is BrowseState.Content -> s.path
        is BrowseState.Failed -> s.path
        BrowseState.Loading -> null
    }
    LaunchedEffect(currentPath) {
        if (searchActive) {
            searchQuery = ""
            searchActive = false
        }
    }

    BackHandler {
        if (searchActive) {
            searchQuery = ""
            searchActive = false
        } else if (!viewModel.goUp()) {
            onBack()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (searchActive) {
                        SearchInputField(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            placeholder = stringResource(R.string.remote_browse_search_hint),
                        )
                    } else {
                        Text(
                            text = titleFor(state),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (searchActive) {
                                searchQuery = ""
                                searchActive = false
                            } else if (!viewModel.goUp()) {
                                onBack()
                            }
                        },
                        modifier = Modifier.semantics { contentDescription = upLabel },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    if (searchActive) {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = null)
                            }
                        }
                    } else {
                        IconButton(onClick = { searchActive = true }) {
                            Icon(
                                Icons.Outlined.Search,
                                contentDescription = stringResource(R.string.remote_browse_search),
                            )
                        }
                        IconButton(onClick = { gridMode = !gridMode }) {
                            Icon(
                                imageVector = if (gridMode) Icons.AutoMirrored.Outlined.ViewList else Icons.Outlined.GridView,
                                contentDescription = stringResource(
                                    if (gridMode) R.string.remote_browse_view_list else R.string.remote_browse_view_grid,
                                ),
                            )
                        }
                        Box {
                            IconButton(onClick = { sortMenuOpen = true }) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.Sort,
                                    contentDescription = stringResource(R.string.remote_browse_sort),
                                )
                            }
                            SortDropdownMenu(
                                expanded = sortMenuOpen,
                                current = sortMode,
                                onSelect = {
                                    sortMode = it
                                    sortMenuOpen = false
                                },
                                onDismiss = { sortMenuOpen = false },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (state is BrowseState.Content) {
                val content = state as BrowseState.Content
                BreadcrumbBar(
                    path = content.path,
                    rootPath = content.rootPath,
                    onSelectPath = viewModel::openDir,
                )
            }
            BrowseBody(
                state = state,
                covers = covers,
                gridMode = gridMode,
                sortMode = sortMode,
                searchQuery = searchQuery,
                onFolder = viewModel::openDir,
                onBookTap = { entry, orderedBooks ->
                    viewModel.onEntryTap(entry, onOpenBook, orderedBooks)
                },
                onRefresh = viewModel::refreshCurrent,
                onRetry = viewModel::retry,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SearchInputField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
) {
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        textStyle = MaterialTheme.typography.titleMedium.copy(
            color = MaterialTheme.colorScheme.onSurface,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                inner()
            }
        },
    )
}

@Composable
private fun SortDropdownMenu(
    expanded: Boolean,
    current: BrowseSort,
    onSelect: (BrowseSort) -> Unit,
    onDismiss: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        val options = listOf(
            BrowseSort.NAME_ASC to R.string.remote_browse_sort_name_asc,
            BrowseSort.NAME_DESC to R.string.remote_browse_sort_name_desc,
            BrowseSort.SIZE_DESC to R.string.remote_browse_sort_size_desc,
            BrowseSort.SIZE_ASC to R.string.remote_browse_sort_size_asc,
        )
        options.forEach { (mode, labelRes) ->
            DropdownMenuItem(
                text = { Text(stringResource(labelRes)) },
                trailingIcon = if (mode == current) {
                    { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                } else {
                    null
                },
                onClick = { onSelect(mode) },
            )
        }
    }
}

@Composable
private fun BreadcrumbBar(
    path: String,
    rootPath: String,
    onSelectPath: (String) -> Unit,
) {
    val rootLabel = stringResource(R.string.remote_browse_root)
    val crumbs = remember(path, rootPath, rootLabel) { buildBreadcrumbs(path, rootPath, rootLabel) }
    val rowState = rememberLazyListState()
    LaunchedEffect(crumbs.size) {
        if (crumbs.isNotEmpty()) rowState.animateScrollToItem(crumbs.lastIndex)
    }
    Column {
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            itemsIndexed(crumbs) { index, crumb ->
                val isLast = index == crumbs.lastIndex
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isLast) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        Color.Transparent
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !isLast) { onSelectPath(crumb.path) },
                ) {
                    Text(
                        text = crumb.label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isLast) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                if (!isLast) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

private data class Breadcrumb(val label: String, val path: String)

private fun buildBreadcrumbs(path: String, rootPath: String, rootLabel: String): List<Breadcrumb> {
    val cleanRoot = if (rootPath == "/") "/" else rootPath.trimEnd('/')
    val cleanPath = if (path == "/") "/" else path.trimEnd('/')
    val result = mutableListOf(Breadcrumb(cleanRoot.substringAfterLast('/').ifEmpty { rootLabel }, cleanRoot))
    if (cleanPath == cleanRoot) return result
    val relative = if (cleanRoot == "/") {
        cleanPath.removePrefix("/")
    } else {
        cleanPath.removePrefix("$cleanRoot/")
    }
    var acc = cleanRoot
    relative.split('/').filter { it.isNotEmpty() }.forEach { seg ->
        acc = if (acc == "/") "/$seg" else "$acc/$seg"
        result.add(Breadcrumb(seg, acc))
    }
    return result
}

@Composable
private fun titleFor(state: BrowseState): String {
    val fallback = stringResource(R.string.remote_browse_title)
    return when (state) {
        BrowseState.Loading -> fallback
        is BrowseState.Content -> state.path.substringAfterLast('/').ifEmpty { fallback }
        is BrowseState.Failed -> state.path.substringAfterLast('/').ifEmpty { fallback }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowseBody(
    state: BrowseState,
    covers: Map<String, CoverState>,
    gridMode: Boolean,
    sortMode: BrowseSort,
    searchQuery: String,
    onFolder: (String) -> Unit,
    onBookTap: (RemoteEntry, List<RemoteEntry>) -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        BrowseState.Loading -> LoadingPane(modifier)
        is BrowseState.Failed -> FailedPane(onRetry = onRetry, modifier = modifier)
        is BrowseState.Content -> {
            val displayed = remember(state.entries, sortMode, searchQuery) {
                val filtered = if (searchQuery.isBlank()) {
                    state.entries
                } else {
                    val needle = searchQuery.trim().lowercase(Locale.ROOT)
                    state.entries.filter { it.name.lowercase(Locale.ROOT).contains(needle) }
                }
                val comparator = when (sortMode) {
                    BrowseSort.NAME_ASC -> compareBy<RemoteEntry> { !it.isDirectory }
                        .thenBy(NaturalOrder) { it.name }
                    BrowseSort.NAME_DESC -> compareBy<RemoteEntry> { !it.isDirectory }
                        .thenByDescending(NaturalOrder) { it.name }
                    BrowseSort.SIZE_DESC -> compareBy<RemoteEntry> { !it.isDirectory }
                        .thenByDescending<RemoteEntry> { it.sizeBytes }
                        .thenBy(NaturalOrder) { it.name }
                    BrowseSort.SIZE_ASC -> compareBy<RemoteEntry> { !it.isDirectory }
                        .thenBy<RemoteEntry> { it.sizeBytes }
                        .thenBy(NaturalOrder) { it.name }
                }
                filtered.sortedWith(comparator)
            }
            val orderedBooks = remember(displayed) { displayed.filter { !it.isDirectory } }
            val folderCount = remember(displayed) { displayed.count { it.isDirectory } }
            val bookCount = orderedBooks.size

            PullToRefreshBox(
                isRefreshing = false,
                onRefresh = onRefresh,
                modifier = modifier.fillMaxSize(),
            ) {
                if (displayed.isEmpty()) {
                    EmptyPane(
                        message = stringResource(
                            if (searchQuery.isNotBlank()) R.string.remote_browse_no_matches else R.string.remote_browse_empty,
                        ),
                    )
                } else {
                    Column(Modifier.fillMaxSize()) {
                        DirectorySummaryBar(folderCount = folderCount, bookCount = bookCount)
                        if (gridMode) {
                            EntryGrid(
                                entries = displayed,
                                covers = covers,
                                onFolder = onFolder,
                                onBookTap = { entry -> onBookTap(entry, orderedBooks) },
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            EntryList(
                                entries = displayed,
                                covers = covers,
                                onFolder = onFolder,
                                onBookTap = { entry -> onBookTap(entry, orderedBooks) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectorySummaryBar(folderCount: Int, bookCount: Int) {
    val text = when {
        folderCount > 0 && bookCount > 0 -> stringResource(R.string.remote_browse_summary_both, folderCount, bookCount)
        folderCount > 0 -> stringResource(R.string.remote_browse_summary_folders, folderCount)
        else -> stringResource(R.string.remote_browse_summary_books, bookCount)
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
private fun LoadingPane(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.remote_browse_loading)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            Modifier.semantics { contentDescription = label },
        )
    }
}

@Composable
private fun EmptyPane(message: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(24.dp),
        )
    }
}

@Composable
private fun FailedPane(onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.remote_retry)
    Column(
        modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.remote_browse_failed))
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = onRetry,
            modifier = Modifier.semantics { contentDescription = label },
        ) {
            Text(stringResource(R.string.remote_retry))
        }
    }
}

@Composable
private fun EntryGrid(
    entries: List<RemoteEntry>,
    covers: Map<String, CoverState>,
    onFolder: (String) -> Unit,
    onBookTap: (RemoteEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(GRID_CELL_WIDTH_DP.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        items(entries, key = { it.path }) { entry ->
            if (entry.isDirectory) {
                FolderGridCard(entry = entry, onOpen = { onFolder(entry.path) })
            } else {
                BookGridCard(
                    entry = entry,
                    cover = covers[entry.path],
                    onOpen = { onBookTap(entry) },
                )
            }
        }
    }
}

@Composable
private fun EntryList(
    entries: List<RemoteEntry>,
    covers: Map<String, CoverState>,
    onFolder: (String) -> Unit,
    onBookTap: (RemoteEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        contentPadding = PaddingValues(vertical = 4.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        items(entries, key = { it.path }) { entry ->
            if (entry.isDirectory) {
                FolderListRow(entry = entry, onOpen = { onFolder(entry.path) })
            } else {
                BookListRow(
                    entry = entry,
                    cover = covers[entry.path],
                    onOpen = { onBookTap(entry) },
                )
            }
        }
    }
}

@Composable
private fun FolderGridCard(entry: RemoteEntry, onOpen: () -> Unit) {
    val label = stringResource(R.string.remote_browse_folder, entry.name)
    Column(
        Modifier
            .fillMaxWidth()
            .semantics { contentDescription = label }
            .clip(RoundedCornerShape(12.dp))
            .clickable { onOpen() },
    ) {
        ElevatedCard(
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(COVER_ASPECT),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.secondaryContainer,
                                MaterialTheme.colorScheme.primaryContainer,
                            ),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(48.dp),
                )
                FormatBadge(
                    text = stringResource(R.string.remote_browse_folder_type),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = entry.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = CELL_LABEL_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

@Composable
private fun BookGridCard(entry: RemoteEntry, cover: CoverState?, onOpen: () -> Unit) {
    val ext = remember(entry.name) { fileExtensionBadge(entry.name) }
    val sizeText = remember(entry.sizeBytes) { formatBytes(entry.sizeBytes) }
    Column(
        Modifier
            .fillMaxWidth()
            .semantics { contentDescription = entry.name }
            .clip(RoundedCornerShape(12.dp))
            .clickable { onOpen() },
    ) {
        ElevatedCard(
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(COVER_ASPECT),
        ) {
            Box(Modifier.fillMaxSize()) {
                when (cover) {
                    is CoverState.Ready -> CoverImage(bytes = cover.bytes, name = entry.name)
                    else -> FallbackTile(name = entry.name)
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f)),
                            ),
                        ),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (ext.isNotEmpty()) {
                        FormatBadge(text = ext)
                    }
                    if (sizeText.isNotEmpty()) {
                        Text(
                            text = sizeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.92f),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = entry.name.substringBeforeLast('.'),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = CELL_LABEL_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

@Composable
private fun FolderListRow(entry: RemoteEntry, onOpen: () -> Unit) {
    val label = stringResource(R.string.remote_browse_folder, entry.name)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = label }
            .clickable { onOpen() }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.remote_browse_folder_type),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BookListRow(entry: RemoteEntry, cover: CoverState?, onOpen: () -> Unit) {
    val ext = remember(entry.name) { fileExtensionBadge(entry.name) }
    val sizeText = remember(entry.sizeBytes) { formatBytes(entry.sizeBytes) }
    val meta = listOf(ext, sizeText).filter { it.isNotEmpty() }.joinToString(" · ")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = entry.name }
            .clickable { onOpen() }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(width = 48.dp, height = 64.dp)
                .clip(RoundedCornerShape(8.dp)),
        ) {
            when (cover) {
                is CoverState.Ready -> CoverImage(bytes = cover.bytes, name = entry.name)
                else -> FallbackTile(name = entry.name, compact = true)
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = entry.name.substringBeforeLast('.'),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FormatBadge(text: String, modifier: Modifier = Modifier) {
    Surface(
        color = Color.Black.copy(alpha = 0.65f),
        shape = RoundedCornerShape(6.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun CoverImage(bytes: ByteArray, name: String) {
    var bitmap by remember(bytes) { mutableStateOf<Bitmap?>(null) }
    val cellPx = with(LocalDensity.current) { GRID_CELL_WIDTH_DP.dp.toPx() }.toInt()
    LaunchedEffect(bytes) {
        bitmap = withContext(Dispatchers.Default) {
            runCatching {
                ThumbDecoder.decode(bytes, ThumbRequest.snapWidth(cellPx))
            }.getOrNull()
        }
    }
    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded.asImageBitmap(),
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        FallbackTile(name = name)
    }
}

@Composable
private fun FallbackTile(name: String, compact: Boolean = false) {
    val label = stringResource(R.string.remote_browse_no_cover, name)
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.MenuBook,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(if (compact) 22.dp else 36.dp),
        )
    }
}

private fun fileExtensionBadge(name: String): String =
    name.substringAfterLast('.', "").uppercase(Locale.ROOT).take(5)

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

private const val GRID_CELL_WIDTH_DP = 116
private const val CELL_LABEL_LINES = 2
private const val COVER_ASPECT = 2f / 3f
