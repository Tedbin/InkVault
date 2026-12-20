package com.absolutex.feature.remote

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.absolutex.core.ui.AbsxShimmerPlaceholder
import com.absolutex.core.ui.Ink
import com.absolutex.core.ui.tabular
import com.absolutex.source.NaturalOrder
import java.util.Locale

private enum class BrowseSort(val order: BrowseSortOrder, val ascending: Boolean) {
    NAME_ASC(BrowseSortOrder.NAME, true),
    NAME_DESC(BrowseSortOrder.NAME, false),
    MTIME_DESC(BrowseSortOrder.LAST_MODIFIED, false),
    MTIME_ASC(BrowseSortOrder.LAST_MODIFIED, true),
    SIZE_DESC(BrowseSortOrder.SIZE, false),
    SIZE_ASC(BrowseSortOrder.SIZE, true),
}

/**
 * Folder browser styled with Ink Editorial OLED v2:
 * solid true-black sticky breadcrumb bar (`#E6000000` + `1dp` hairline, zero blur),
 * `>= 48dp` touch targets, name/mtime/size sorting, scatter-image banner, and shimmer loading.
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

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val canvasColor = if (isDark) Ink.Black else MaterialTheme.colorScheme.background
    val topBarColor = if (isDark) Ink.ScrimSolid else MaterialTheme.colorScheme.surface
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant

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
        containerColor = canvasColor,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = topBarColor,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                        actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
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
                                    onSelect = { selected ->
                                        sortMode = selected
                                        sortMenuOpen = false
                                        viewModel.setSortOrder(selected.order, selected.ascending)
                                    },
                                    onDismiss = { sortMenuOpen = false },
                                )
                            }
                        }
                    },
                )
                HorizontalDivider(thickness = 1.dp, color = hairlineColor)
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(canvasColor)
                .padding(padding),
        ) {
            if (state is BrowseState.Content) {
                val content = state as BrowseState.Content
                BreadcrumbBar(
                    path = content.path,
                    rootPath = content.rootPath,
                    isDark = isDark,
                    onSelectPath = viewModel::openDir,
                )
            }
            BrowseBody(
                state = state,
                covers = covers,
                isDark = isDark,
                gridMode = gridMode,
                sortMode = sortMode,
                searchQuery = searchQuery,
                onFolder = viewModel::openDir,
                onOpenScatterFolder = { path ->
                    val folderEntry = RemoteEntry(
                        name = path.substringAfterLast('/').ifEmpty { path },
                        path = path,
                        isDirectory = false,
                        sizeBytes = 0L,
                    )
                    onOpenBook(viewModel.readerUriFor(folderEntry))
                },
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
            BrowseSort.MTIME_DESC to R.string.remote_browse_sort_mtime_desc,
            BrowseSort.MTIME_ASC to R.string.remote_browse_sort_mtime_asc,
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
    isDark: Boolean,
    onSelectPath: (String) -> Unit,
) {
    val rootLabel = stringResource(R.string.remote_browse_root)
    val crumbs = remember(path, rootPath, rootLabel) { buildBreadcrumbs(path, rootPath, rootLabel) }
    val rowState = rememberLazyListState()
    LaunchedEffect(crumbs.size) {
        if (crumbs.isNotEmpty()) rowState.animateScrollToItem(crumbs.lastIndex)
    }
    val barColor = if (isDark) Ink.ScrimSolid else MaterialTheme.colorScheme.surface
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant

    Column(modifier = Modifier.background(barColor)) {
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            itemsIndexed(crumbs) { index, crumb ->
                val isLast = index == crumbs.lastIndex
                val chipBg = when {
                    isLast && isDark -> Ink.PanelHigh
                    isLast -> MaterialTheme.colorScheme.secondaryContainer
                    else -> Color.Transparent
                }
                val chipBorder = if (isLast && isDark) BorderStroke(1.dp, Ink.Hairline) else null
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = chipBg,
                    border = chipBorder,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !isLast) { onSelectPath(crumb.path) },
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 10.dp),
                    ) {
                        Text(
                            text = crumb.label,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isLast) {
                                MaterialTheme.colorScheme.onBackground
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                        )
                    }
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
        HorizontalDivider(thickness = 1.dp, color = hairlineColor)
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
    isDark: Boolean,
    gridMode: Boolean,
    sortMode: BrowseSort,
    searchQuery: String,
    onFolder: (String) -> Unit,
    onOpenScatterFolder: (String) -> Unit,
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
                    BrowseSort.MTIME_DESC -> compareBy<RemoteEntry> { !it.isDirectory }
                        .thenByDescending { it.lastModifiedMs }
                        .thenBy(NaturalOrder) { it.name }
                    BrowseSort.MTIME_ASC -> compareBy<RemoteEntry> { !it.isDirectory }
                        .thenBy { it.lastModifiedMs }
                        .thenBy(NaturalOrder) { it.name }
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
                if (displayed.isEmpty() && !state.hasScatterImages) {
                    EmptyPane(
                        message = stringResource(
                            if (searchQuery.isNotBlank()) R.string.remote_browse_no_matches else R.string.remote_browse_empty,
                        ),
                    )
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (state.hasScatterImages) {
                            ScatterImageBanner(
                                count = state.imageEntryCount,
                                isDark = isDark,
                                onOpenAsComic = { onOpenScatterFolder(state.path) },
                            )
                        }
                        if (displayed.isNotEmpty()) {
                            DirectorySummaryBar(folderCount = folderCount, bookCount = bookCount)
                            if (gridMode) {
                                EntryGrid(
                                    entries = displayed,
                                    covers = covers,
                                    isDark = isDark,
                                    onFolder = onFolder,
                                    onBookTap = { entry -> onBookTap(entry, orderedBooks) },
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                EntryList(
                                    entries = displayed,
                                    covers = covers,
                                    isDark = isDark,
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
}

@Composable
private fun ScatterImageBanner(
    count: Int,
    isDark: Boolean,
    onOpenAsComic: () -> Unit,
) {
    val actionLabel = stringResource(R.string.remote_browse_scatter_action)
    Surface(
        color = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Collections,
                contentDescription = null,
                tint = Ink.SignalCaching,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.remote_browse_scatter_banner, count),
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onOpenAsComic,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .semantics { contentDescription = actionLabel },
            ) {
                Text(actionLabel)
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
        style = MaterialTheme.typography.labelMedium.tabular(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
private fun LoadingPane(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.remote_browse_loading)
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 12.dp)
            .semantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AbsxShimmerPlaceholder(
            modifier = Modifier
                .width(140.dp)
                .height(14.dp)
                .clip(RoundedCornerShape(4.dp)),
        )
        repeat(2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                repeat(3) {
                    AbsxShimmerPlaceholder(
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(COVER_ASPECT)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                }
            }
        }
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
        modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.remote_browse_failed),
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = onRetry,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .semantics { contentDescription = label },
        ) {
            Text(label)
        }
    }
}

@Composable
private fun EntryGrid(
    entries: List<RemoteEntry>,
    covers: Map<String, CoverState>,
    isDark: Boolean,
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
                FolderGridCard(entry = entry, isDark = isDark, onOpen = { onFolder(entry.path) })
            } else {
                BookGridCard(
                    entry = entry,
                    cover = covers[entry.path],
                    isDark = isDark,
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
    isDark: Boolean,
    onFolder: (String) -> Unit,
    onBookTap: (RemoteEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        items(entries, key = { it.path }) { entry ->
            if (entry.isDirectory) {
                FolderListRow(entry = entry, isDark = isDark, onOpen = { onFolder(entry.path) })
            } else {
                BookListRow(
                    entry = entry,
                    cover = covers[entry.path],
                    isDark = isDark,
                    onOpen = { onBookTap(entry) },
                )
            }
        }
    }
}

@Composable
private fun FolderGridCard(entry: RemoteEntry, isDark: Boolean, onOpen: () -> Unit) {
    val label = stringResource(R.string.remote_browse_folder, entry.name)
    val panelColor = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant

    Column(
        Modifier
            .fillMaxWidth()
            .semantics { contentDescription = label }
            .clip(RoundedCornerShape(10.dp))
            .clickable { onOpen() },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(COVER_ASPECT)
                .clip(RoundedCornerShape(10.dp))
                .background(panelColor)
                .border(1.dp, hairlineColor, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(44.dp),
            )
            FormatBadge(
                text = stringResource(R.string.remote_browse_folder_type),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = entry.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = CELL_LABEL_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

@Composable
private fun BookGridCard(
    entry: RemoteEntry,
    cover: CoverState?,
    isDark: Boolean,
    onOpen: () -> Unit,
) {
    val ext = remember(entry.name) { fileExtensionBadge(entry.name) }
    val sizeText = remember(entry.sizeBytes) { formatBytes(entry.sizeBytes) }
    val hairlineColor = if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant

    Column(
        Modifier
            .fillMaxWidth()
            .semantics { contentDescription = entry.name }
            .clip(RoundedCornerShape(10.dp))
            .clickable { onOpen() },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(COVER_ASPECT)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer)
                .border(1.dp, hairlineColor, RoundedCornerShape(10.dp)),
        ) {
            when (cover) {
                is CoverState.Ready -> CoverImage(bitmap = cover.bitmap, name = entry.name)
                else -> FallbackTile(name = entry.name, isDark = isDark)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Ink.ScrimSolid),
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
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = Ink.Paper,
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = entry.name.substringBeforeLast('.'),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = CELL_LABEL_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

@Composable
private fun FolderListRow(entry: RemoteEntry, isDark: Boolean, onOpen: () -> Unit) {
    val label = stringResource(R.string.remote_browse_folder, entry.name)
    Surface(
        color = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .semantics { contentDescription = label }
            .clickable { onOpen() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (isDark) Ink.PanelRaised else MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.remote_browse_folder_type),
                    style = MaterialTheme.typography.labelSmall,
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
}

@Composable
private fun BookListRow(
    entry: RemoteEntry,
    cover: CoverState?,
    isDark: Boolean,
    onOpen: () -> Unit,
) {
    val ext = remember(entry.name) { fileExtensionBadge(entry.name) }
    val sizeText = remember(entry.sizeBytes) { formatBytes(entry.sizeBytes) }
    val meta = listOf(ext, sizeText).filter { it.isNotEmpty() }.joinToString(" · ")
    Surface(
        color = if (isDark) Ink.Panel else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .semantics { contentDescription = entry.name }
            .clickable { onOpen() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(width = 44.dp, height = 60.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .border(1.dp, if (isDark) Ink.Hairline else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
            ) {
                when (cover) {
                    is CoverState.Ready -> CoverImage(bitmap = cover.bitmap, name = entry.name)
                    else -> FallbackTile(name = entry.name, isDark = isDark, compact = true)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = entry.name.substringBeforeLast('.'),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (meta.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun FormatBadge(text: String, modifier: Modifier = Modifier) {
    Surface(
        color = Ink.ScrimSolid,
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(1.dp, Ink.Hairline),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.tabular(),
            fontWeight = FontWeight.SemiBold,
            color = Ink.Paper,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun CoverImage(bitmap: Bitmap, name: String) {
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = name,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun FallbackTile(name: String, isDark: Boolean, compact: Boolean = false) {
    val label = stringResource(R.string.remote_browse_no_cover, name)
    Box(
        Modifier
            .fillMaxSize()
            .background(if (isDark) Ink.PanelRaised else MaterialTheme.colorScheme.surfaceVariant)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.MenuBook,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(if (compact) 20.dp else 34.dp),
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
