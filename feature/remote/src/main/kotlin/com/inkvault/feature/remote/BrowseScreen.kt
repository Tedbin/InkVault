package com.inkvault.feature.remote

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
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
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.LibraryAddCheck
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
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
import com.inkvault.core.ui.AbsxShimmerPlaceholder
import com.inkvault.core.ui.Ink
import com.inkvault.core.ui.InkDefaults
import com.inkvault.core.ui.Motion
import com.inkvault.core.ui.tabular
import com.inkvault.remote.core.encodeRemoteUri
import com.inkvault.source.NaturalOrder
import java.text.SimpleDateFormat
import java.util.Date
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
    paused: Boolean = false,
    onOpenBook: (String) -> Unit = {},
    onBack: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val covers by viewModel.coversByPath.collectAsStateWithLifecycle()
    val pinnedDirs by viewModel.pinnedDirs.collectAsStateWithLifecycle()
    val favoriteDirs by viewModel.favoriteDirs.collectAsStateWithLifecycle()
    val mountedDirs by viewModel.mountedDirs.collectAsStateWithLifecycle()
    val offlineStates by viewModel.offlineStates.collectAsStateWithLifecycle()
    val folderItemCounts by viewModel.folderItemCounts.collectAsStateWithLifecycle()
    val upLabel = stringResource(R.string.remote_browse_up)

    // UI Spec §4.2: default to compact list view; users can toggle to separated folder + cover grid.
    var gridMode by rememberSaveable { mutableStateOf(false) }
    var sortMode by rememberSaveable { mutableStateOf(BrowseSort.NAME_ASC) }
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var overflowMenuOpen by remember { mutableStateOf(false) }
    val listStates = remember { mutableMapOf<String, LazyListState>() }
    val gridStates = remember { mutableMapOf<String, LazyGridState>() }

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val canvasColor = MaterialTheme.colorScheme.background
    val topBarColor = MaterialTheme.colorScheme.surface
    val hairlineColor = MaterialTheme.colorScheme.outlineVariant

    val currentPath = when (val s = state) {
        is BrowseState.Content -> s.path
        is BrowseState.Failed -> s.path
        BrowseState.Loading -> null
    }
    var previousPath by remember { mutableStateOf<String?>(null) }
    var navForward by remember { mutableStateOf(true) }
    LaunchedEffect(currentPath) {
        if (currentPath != null && previousPath != null && currentPath != previousPath) {
            val prevDepth = previousPath!!.trimEnd('/').count { it == '/' }
            val nextDepth = currentPath.trimEnd('/').count { it == '/' }
            navForward = nextDepth >= prevDepth
        }
        if (currentPath != null) previousPath = currentPath
        if (searchActive) {
            searchQuery = ""
            searchActive = false
        }
    }

    // Issue #26 & #46: disable BackHandler when covered by OverlaySheet (paused) or at server
    // root so Predictive Back targets the active reader/sheet or NavHost without interference.
    val canGoUp = state.canGoUp()
    BackHandler(enabled = !paused && (searchActive || canGoUp)) {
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
                    colors = InkDefaults.topAppBarColors(),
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
                            Box {
                                IconButton(onClick = { overflowMenuOpen = true }) {
                                    Icon(
                                        Icons.Filled.MoreVert,
                                        contentDescription = stringResource(R.string.remote_browse_more),
                                    )
                                }
                                BrowseOverflowMenu(
                                    expanded = overflowMenuOpen,
                                    gridMode = gridMode,
                                    hasCurrentPath = currentPath != null,
                                    isPinned = currentPath != null && currentPath in pinnedDirs,
                                    isFavorited = currentPath != null && currentPath in favoriteDirs,
                                    isMounted = currentPath != null && currentPath in mountedDirs,
                                    onToggleView = {
                                        overflowMenuOpen = false
                                        gridMode = !gridMode
                                    },
                                    onTogglePin = {
                                        overflowMenuOpen = false
                                        viewModel.togglePinCurrent()
                                    },
                                    onToggleFavorite = {
                                        overflowMenuOpen = false
                                        viewModel.toggleFavoriteCurrent()
                                    },
                                    onToggleMount = {
                                        overflowMenuOpen = false
                                        viewModel.toggleMountCurrent()
                                    },
                                    onDismiss = { overflowMenuOpen = false },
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
                    serverTitle = content.serverTitle,
                    onSelectPath = viewModel::openDir,
                )
                if (pinnedDirs.isNotEmpty()) {
                    PinnedFoldersRow(
                        pinnedDirs = pinnedDirs.sorted(),
                        currentPath = content.path,
                        onSelectPath = viewModel::openDir,
                    )
                }
            }
            AnimatedContent(
                targetState = state,
                contentKey = { s ->
                    when (s) {
                        is BrowseState.Content -> "c:${s.path}"
                        is BrowseState.Failed -> "f:${s.path}"
                        BrowseState.Loading -> "loading"
                    }
                },
                transitionSpec = {
                    val dir = if (navForward) 1 else -1
                    (slideInHorizontally(Motion.sharedAxisSlide()) { (it * DIR_ENTER_FRACTION * dir).toInt() } +
                        fadeIn(Motion.sharedAxisFadeIn())) togetherWith
                        (slideOutHorizontally(Motion.sharedAxisSlide()) { (-it * DIR_EXIT_FRACTION * dir).toInt() } +
                            fadeOut(Motion.sharedAxisFadeOut()))
                },
                modifier = Modifier.weight(1f),
                label = "browseDirectory",
            ) { shownState ->
                BrowseBody(
                    state = shownState,
                    covers = covers,
                    listStates = listStates,
                    gridStates = gridStates,
                    gridMode = gridMode,
                    sortMode = sortMode,
                    searchQuery = searchQuery,
                    onFolder = { path ->
                        navForward = true
                        viewModel.openDir(path)
                    },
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
                    serverId = viewModel.serverId,
                    offlineStates = offlineStates,
                    pinnedDirs = pinnedDirs,
                    favoriteDirs = favoriteDirs,
                    mountedDirs = mountedDirs,
                    folderItemCounts = folderItemCounts,
                    onTogglePinFolder = viewModel::togglePinDir,
                    onToggleFavoriteFolder = { entry -> viewModel.toggleFavoriteDir(entry.path, entry.name) },
                    onToggleMountFolder = viewModel::toggleMountDir,
                    onDownloadOffline = viewModel::queueOfflineDownload,
                    modifier = Modifier.fillMaxSize(),
                )
            }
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


@Suppress("LongMethod")
@Composable
private fun BrowseOverflowMenu(
    expanded: Boolean,
    gridMode: Boolean,
    hasCurrentPath: Boolean,
    isPinned: Boolean,
    isFavorited: Boolean,
    isMounted: Boolean,
    onToggleView: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleMount: () -> Unit,
    onDismiss: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = {
                Text(
                    stringResource(
                        if (gridMode) R.string.remote_browse_view_list else R.string.remote_browse_view_grid,
                    ),
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = if (gridMode) Icons.AutoMirrored.Outlined.ViewList else Icons.Outlined.GridView,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            },
            onClick = onToggleView,
        )
        if (hasCurrentPath) {
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(
                            if (isPinned) R.string.remote_unpin_folder else R.string.remote_pin_folder,
                        ),
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = if (isPinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                        contentDescription = null,
                        tint = if (isPinned) Ink.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                },
                onClick = onTogglePin,
            )
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(
                            if (isFavorited) R.string.remote_unfavorite_folder else R.string.remote_favorite_folder,
                        ),
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = if (isFavorited) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                        contentDescription = null,
                        tint = if (isFavorited) Ink.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                },
                onClick = onToggleFavorite,
            )
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(
                            if (isMounted) R.string.remote_unmount_folder else R.string.remote_mount_folder,
                        ),
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = if (isMounted) Icons.Filled.LibraryAddCheck else Icons.Outlined.LibraryAdd,
                        contentDescription = null,
                        tint = if (isMounted) Ink.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                },
                onClick = onToggleMount,
            )
        }
    }
}

@Composable
private fun BreadcrumbBar(
    path: String,
    rootPath: String,
    serverTitle: String = "",
    onSelectPath: (String) -> Unit,
) {
    val rootLabel = serverTitle.ifBlank { stringResource(R.string.remote_browse_root) }
    val crumbs = remember(path, rootPath, rootLabel) { buildBreadcrumbs(path, rootPath, rootLabel) }
    val rowState = rememberLazyListState()
    LaunchedEffect(crumbs.size) {
        if (crumbs.isNotEmpty()) rowState.animateScrollToItem(crumbs.lastIndex)
    }
    val colors = MaterialTheme.colorScheme
    Column(modifier = Modifier.background(colors.surface)) {
        LazyRow(
            state = rowState,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            itemsIndexed(crumbs) { index, crumb ->
                val isLast = index == crumbs.lastIndex
                val chipShape = RoundedCornerShape(999.dp)
                val chipBg = if (isLast) colors.primaryContainer else Color.Transparent
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp)
                        .clip(chipShape)
                        .clickable(enabled = !isLast) { onSelectPath(crumb.path) },
                ) {
                    Surface(
                        shape = chipShape,
                        color = chipBg,
                        modifier = Modifier.heightIn(min = 32.dp),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = crumb.label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isLast) {
                                    colors.onPrimaryContainer
                                } else {
                                    colors.onSurfaceVariant
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (!isLast) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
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
        is BrowseState.Content -> state.path.substringAfterLast('/').ifEmpty {
            state.serverTitle.ifEmpty { fallback }
        }
        is BrowseState.Failed -> state.path.substringAfterLast('/').ifEmpty {
            state.serverTitle.ifEmpty { fallback }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowseBody(
    state: BrowseState,
    covers: Map<String, CoverState>,
    listStates: MutableMap<String, LazyListState>,
    gridStates: MutableMap<String, LazyGridState>,
    gridMode: Boolean,
    sortMode: BrowseSort,
    searchQuery: String,
    onFolder: (String) -> Unit,
    onOpenScatterFolder: (String) -> Unit,
    onBookTap: (RemoteEntry, List<RemoteEntry>) -> Unit,
    onRefresh: () -> Unit,
    onRetry: () -> Unit,
    serverId: String = "",
    offlineStates: Map<String, String> = emptyMap(),
    pinnedDirs: Set<String> = emptySet(),
    favoriteDirs: Set<String> = emptySet(),
    mountedDirs: Set<String> = emptySet(),
    folderItemCounts: Map<String, Int> = emptyMap(),
    onTogglePinFolder: (String) -> Unit = {},
    onToggleFavoriteFolder: (RemoteEntry) -> Unit = {},
    onToggleMountFolder: (String) -> Unit = {},
    onDownloadOffline: ((RemoteEntry) -> Unit)? = null,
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
                                                onOpenAsComic = { onOpenScatterFolder(state.path) },
                            )
                        }
                        if (displayed.isNotEmpty()) {
                            DirectorySummaryBar(folderCount = folderCount, bookCount = bookCount)
                            if (gridMode) {
                                val gridState = remember(state.path) {
                                    gridStates.getOrPut(state.path) { LazyGridState() }
                                }
                                EntryGrid(
                                    entries = displayed,
                                    covers = covers,
                                    gridState = gridState,
                                    onFolder = onFolder,
                                    onBookTap = { entry -> onBookTap(entry, orderedBooks) },
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                val listState = remember(state.path) {
                                    listStates.getOrPut(state.path) { LazyListState() }
                                }
                                EntryList(
                                    entries = displayed,
                                    covers = covers,
                                    listState = listState,
                                    serverId = serverId,
                                    offlineStates = offlineStates,
                                    pinnedDirs = pinnedDirs,
                                    favoriteDirs = favoriteDirs,
                                    mountedDirs = mountedDirs,
                                    folderItemCounts = folderItemCounts,
                                    onFolder = onFolder,
                                    onTogglePinFolder = onTogglePinFolder,
                                    onToggleFavoriteFolder = onToggleFavoriteFolder,
                                    onToggleMountFolder = onToggleMountFolder,
                                    onBookTap = { entry -> onBookTap(entry, orderedBooks) },
                                    onDownloadOffline = onDownloadOffline,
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
    onOpenAsComic: () -> Unit,
) {
    val actionLabel = stringResource(R.string.remote_browse_scatter_action)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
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
    gridState: LazyGridState,
    onFolder: (String) -> Unit,
    onBookTap: (RemoteEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val folders = remember(entries) { entries.filter { it.isDirectory } }
    val books = remember(entries) { entries.filter { !it.isDirectory } }
    val folderPairs = remember(folders) { folders.chunked(2) }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(GRID_CELL_WIDTH_DP.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        if (folderPairs.isNotEmpty()) {
            items(
                items = folderPairs,
                key = { pair -> "folder-row:${pair.first().path}" },
                span = { GridItemSpan(maxLineSpan) },
            ) { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    pair.forEach { folder ->
                        FolderGridCard(
                            entry = folder,
                            onOpen = { onFolder(folder.path) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        items(books, key = { it.path }) { entry ->
            BookGridCard(
                entry = entry,
                cover = covers[entry.path],
                onOpen = { onBookTap(entry) },
            )
        }
    }
}

@Composable
private fun EntryList(
    entries: List<RemoteEntry>,
    covers: Map<String, CoverState>,
    listState: LazyListState,
    serverId: String = "",
    offlineStates: Map<String, String> = emptyMap(),
    pinnedDirs: Set<String> = emptySet(),
    favoriteDirs: Set<String> = emptySet(),
    mountedDirs: Set<String> = emptySet(),
    folderItemCounts: Map<String, Int> = emptyMap(),
    onFolder: (String) -> Unit,
    onTogglePinFolder: (String) -> Unit = {},
    onToggleFavoriteFolder: (RemoteEntry) -> Unit = {},
    onToggleMountFolder: (String) -> Unit = {},
    onBookTap: (RemoteEntry) -> Unit,
    onDownloadOffline: ((RemoteEntry) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        items(entries, key = { it.path }) { entry ->
            if (entry.isDirectory) {
                val cleanPath = if (entry.path == "/") "/" else entry.path.trimEnd('/')
                FolderListRow(
                    entry = entry,
                    cachedItemCount = folderItemCounts[entry.path] ?: folderItemCounts[cleanPath],
                    isPinned = cleanPath in pinnedDirs || entry.path in pinnedDirs,
                    isFavorited = cleanPath in favoriteDirs || entry.path in favoriteDirs,
                    isMounted = cleanPath in mountedDirs || entry.path in mountedDirs,
                    onOpen = { onFolder(entry.path) },
                    onTogglePin = { onTogglePinFolder(entry.path) },
                    onToggleFavorite = { onToggleFavoriteFolder(entry) },
                    onToggleMount = { onToggleMountFolder(entry.path) },
                )
            } else {
                val offlineState = if (serverId.isNotEmpty()) {
                    offlineStates[encodeRemoteUri(serverId, entry.path)]
                } else {
                    null
                }
                BookListRow(
                    entry = entry,
                    cover = covers[entry.path],
                    offlineState = offlineState,
                    onOpen = { onBookTap(entry) },
                    onDownloadOffline = onDownloadOffline?.let { cb -> { cb(entry) } },
                )
            }
        }
    }
}

/**
 * Compact 56dp flat folder card for Grid mode (UI Spec §4.2): never stretched into a 2:3 vertical
 * cover block and never overlaid with a black "Folder" badge.
 */
@Composable
private fun FolderGridCard(
    entry: RemoteEntry,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.remote_browse_folder, entry.name)
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = modifier
            .heightIn(min = 56.dp)
            .semantics { contentDescription = label }
            .clip(RoundedCornerShape(12.dp))
            .clickable { onOpen() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BookGridCard(
    entry: RemoteEntry,
    cover: CoverState?,
    onOpen: () -> Unit,
) {
    val ext = remember(entry.name) { fileExtensionBadge(entry.name) }
    val sizeText = remember(entry.sizeBytes) { formatBytes(entry.sizeBytes) }
    val hairlineColor = MaterialTheme.colorScheme.outlineVariant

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
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(1.dp, hairlineColor, RoundedCornerShape(10.dp)),
        ) {
            when (cover) {
                is CoverState.Ready -> CoverImage(bitmap = cover.bitmap, name = entry.name)
                else -> FallbackTile(name = entry.name)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Ink.CoverBadgeScrim),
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

@Suppress("LongMethod")
@Composable
private fun FolderListRow(
    entry: RemoteEntry,
    cachedItemCount: Int? = null,
    isPinned: Boolean = false,
    isFavorited: Boolean = false,
    isMounted: Boolean = false,
    onOpen: () -> Unit,
    onTogglePin: () -> Unit = {},
    onToggleFavorite: () -> Unit = {},
    onToggleMount: () -> Unit = {},
) {
    val label = stringResource(R.string.remote_browse_folder, entry.name)
    var rowMenuOpen by remember { mutableStateOf(false) }
    val itemCountText = cachedItemCount?.let { stringResource(R.string.remote_folder_items_count, it) }
    val modifiedText = remember(entry.lastModifiedMs) { formatModifiedDate(entry.lastModifiedMs) }
    val pinnedBadge = if (isPinned) stringResource(R.string.remote_folder_pinned_badge) else null
    val favBadge = if (isFavorited) stringResource(R.string.remote_folder_favorite_badge) else null
    val metadata = listOfNotNull(itemCountText, modifiedText, favBadge, pinnedBadge)
        .filter { it.isNotBlank() }
        .joinToString(" · ")
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(InkDefaults.CompactCardCornerRadius),
        border = InkDefaults.cardBorder(),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .semantics { contentDescription = label }
            .clickable { onOpen() },
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(22.dp),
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
                if (metadata.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = metadata,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box {
                IconButton(onClick = { rowMenuOpen = true }) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.remote_browse_more),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = rowMenuOpen, onDismissRequest = { rowMenuOpen = false }) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (isFavorited) {
                                        R.string.remote_unfavorite_folder
                                    } else {
                                        R.string.remote_favorite_folder
                                    },
                                ),
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = if (isFavorited) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                contentDescription = null,
                                tint = if (isFavorited) Ink.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            rowMenuOpen = false
                            onToggleFavorite()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (isPinned) R.string.remote_unpin_folder else R.string.remote_pin_folder,
                                ),
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = if (isPinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                                contentDescription = null,
                                tint = if (isPinned) Ink.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            rowMenuOpen = false
                            onTogglePin()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (isMounted) R.string.remote_unmount_folder else R.string.remote_mount_folder,
                                ),
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = if (isMounted) {
                                    Icons.Filled.LibraryAddCheck
                                } else {
                                    Icons.Outlined.LibraryAdd
                                },
                                contentDescription = null,
                                tint = if (isMounted) Ink.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            rowMenuOpen = false
                            onToggleMount()
                        },
                    )
                }
            }
        }
    }
}

internal fun formatModifiedDate(epochMs: Long): String? {
    if (epochMs <= 0L) return null
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(epochMs))
}

@Composable
@Suppress("LongMethod")
private fun BookListRow(
    entry: RemoteEntry,
    cover: CoverState?,
    offlineState: String? = null,
    onOpen: () -> Unit,
    onDownloadOffline: (() -> Unit)? = null,
) {
    val ext = remember(entry.name) { fileExtensionBadge(entry.name) }
    val sizeText = remember(entry.sizeBytes) { formatBytes(entry.sizeBytes) }
    val meta = listOf(ext, sizeText).filter { it.isNotEmpty() }.joinToString(" · ")
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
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
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)),
            ) {
                when (cover) {
                    is CoverState.Ready -> CoverImage(bitmap = cover.bitmap, name = entry.name)
                    else -> FallbackTile(name = entry.name, compact = true)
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
            if (onDownloadOffline != null) {
                val ready = offlineState == "READY"
                val queued = offlineState == "DOWNLOADING"
                val desc = stringResource(
                    when {
                        ready -> R.string.remote_offline_ready
                        queued -> R.string.remote_offline_queued
                        else -> R.string.remote_download_offline
                    },
                )
                IconButton(
                    onClick = onDownloadOffline,
                    enabled = !ready,
                    modifier = Modifier.semantics { contentDescription = desc },
                ) {
                    Icon(
                        imageVector = if (ready) Icons.Rounded.CloudDone else Icons.Rounded.CloudDownload,
                        contentDescription = null,
                        tint = if (ready || queued) Ink.Accent else MaterialTheme.colorScheme.onSurfaceVariant,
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
private fun FallbackTile(name: String, compact: Boolean = false) {
    val label = stringResource(R.string.remote_browse_no_cover, name)
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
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

private const val DIR_SLIDE_DIVISOR = 6
private const val DIR_ENTER_FRACTION = 0.14f
private const val DIR_EXIT_FRACTION = 0.10f

@Composable
private fun PinnedFoldersRow(
    pinnedDirs: List<String>,
    currentPath: String,
    onSelectPath: (String) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(pinnedDirs, key = { it }) { dir ->
            val selected = dir == currentPath
            val label = dir.trimEnd('/').substringAfterLast('/').ifBlank { "/" }
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { onSelectPath(dir) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.PushPin,
                        contentDescription = null,
                        tint = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
