package com.inkvault.feature.library

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkvault.core.scan.SortKey
import com.inkvault.core.ui.GlassIconButton
import com.inkvault.core.ui.GlassSegmentedBar
import com.inkvault.core.ui.InkBackdrop
import com.inkvault.core.ui.Motion
import com.inkvault.core.ui.PageHeader
import com.inkvault.core.ui.PageTitle
import com.inkvault.core.ui.rememberHaptics

/**
 * The library screen.
 *
 * The one public entry point of this module — navigation is wired by :app, which is why this
 * takes plain callbacks rather than a NavController.
 */
@Composable
fun LibraryRoute(
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenRemote: () -> Unit = {},
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
    onOpenFile: () -> Unit = {},
    onRescan: () -> Unit = {},
    modifier: Modifier = Modifier,
    paused: Boolean = false,
    externalSection: HomeSection? = null,
    onExternalSectionChange: ((HomeSection) -> Unit)? = null,
    showBottomBar: Boolean = true,
    bottomClearance: Dp? = null,
) {
    val viewModel: LibraryViewModel = hiltViewModel()
    // Pre-warm ReadingStatsViewModel on the shared LIBRARY_ROUTE scope so the very first switch
    // to the History tab paints the stats card on frame 1 with zero vertical layout jump.
    hiltViewModel<ReadingStatsViewModel>()
    LaunchedEffect(externalSection) {
        if (externalSection != null) viewModel.onSectionChange(externalSection)
    }
    val live by viewModel.ui.collectAsStateWithLifecycle()
    // Paused (a book open over the library), the screen keeps its last state instead of following
    // the feed: every page the reader saves changes a progress row, and each would otherwise
    // recompose a grid nobody can see. Unpausing picks up everything that changed meanwhile.
    var frozen by remember { mutableStateOf(live) }
    if (!paused) frozen = live
    val rawState = if (paused) frozen else live
    // Synchronously align section on frame 1 when hosted inside the 4-tab shell so we never
    // render a stale 1-frame Home layout while switching to History.
    val state = remember(rawState, externalSection) {
        if (externalSection != null && rawState.section != externalSection) {
            rawState.copy(section = externalSection).recomputed()
        } else {
            rawState
        }
    }
    val baseActions = remember(viewModel) { viewModel.actions() }
    val actions = if (onExternalSectionChange != null) {
        baseActions.copy(
            onSectionChange = { section ->
                viewModel.onSectionChange(section)
                onExternalSectionChange(section)
            },
        )
    } else {
        baseActions
    }
    LibraryScreen(
        state = state,
        actions = actions,
        onOpenBook = onOpenBook,
        onAddLocation = onAddLocation,
        onOpenSettings = onOpenSettings,
        onOpenRemote = onOpenRemote,
        onOpenRemoteFolder = onOpenRemoteFolder,
        onOpenFile = onOpenFile,
        onRescan = onRescan,
        showBottomBar = showBottomBar,
        bottomClearance = bottomClearance,
        modifier = modifier,
    )
}

/** Every intent the screen can raise, bundled so no composable takes a dozen lambdas. */
internal data class LibraryActions(
    val onQueryChange: (String) -> Unit,
    val onSectionChange: (HomeSection) -> Unit,
    val onSourceFilterChange: (LibrarySourceFilter) -> Unit = {},
    val onReadStatusFilterChange: (ReadStatusFilter) -> Unit = {},
    val onLayoutChange: (BrowseLayout) -> Unit,
    val onSortChange: (SortKey) -> Unit,
    val onGridColumns: (Boolean, Int) -> Unit,
    val onToggleSelection: (String) -> Unit,
    val onClearSelection: () -> Unit,
    val onSelectAll: () -> Unit,
    val onBatch: (BatchAction) -> Unit,
    val onMessageShown: () -> Unit,
    val onFavoriteTypeFilterChange: (FavoriteTypeFilter) -> Unit = {},
    val onUnpinFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
    val onRenamePinnedFolder: (serverId: String, path: String, newAlias: String) -> Unit = { _, _, _ -> },
    val onToggleMountPinnedFolder: (serverId: String, path: String, label: String) -> Unit = { _, _, _ -> },
    val onRemoveFavoriteFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
    val onShelfGroupModeChange: (ShelfGroupMode) -> Unit = {},
    val onToggleFavoriteBook: (String, Boolean) -> Unit = { _, _ -> },
    val onMarkBookRead: (String, Boolean) -> Unit = { _, _ -> },
    val onClearHistory: (Boolean) -> Unit = {},
    val onRefreshRemoteUpdates: () -> Unit = {},
    val onSelectArrivalFolder: (String?) -> Unit = {},
    val onDismissArrival: (String, String) -> Unit = { _, _ -> },
    val onDismissAllArrivals: () -> Unit = {},
)

internal fun LibraryViewModel.actions() = LibraryActions(
    onQueryChange = ::onQueryChange,
    onSectionChange = ::onSectionChange,
    onSourceFilterChange = ::onSourceFilterChange,
    onReadStatusFilterChange = ::onReadStatusFilterChange,
    onLayoutChange = ::onLayoutChange,
    onSortChange = ::onSortChange,
    onGridColumns = ::onGridColumnsChange,
    onToggleSelection = ::onToggleSelection,
    onClearSelection = ::onClearSelection,
    onSelectAll = ::onSelectAllVisible,
    onBatch = ::onBatch,
    onMessageShown = ::onMessageShown,
    onFavoriteTypeFilterChange = ::onFavoriteTypeFilterChange,
    onUnpinFolder = ::onUnpinFolder,
    onRenamePinnedFolder = ::onRenamePinnedFolder,
    onToggleMountPinnedFolder = ::onToggleMountPinnedFolder,
    onRemoveFavoriteFolder = ::onRemoveFavoriteFolder,
    onShelfGroupModeChange = ::onShelfGroupModeChange,
    onToggleFavoriteBook = ::onToggleFavoriteBook,
    onMarkBookRead = ::onMarkBookRead,
    onClearHistory = ::onClearHistory,
    onRefreshRemoteUpdates = { onRefreshRemoteUpdates(force = true) },
    onSelectArrivalFolder = ::onSelectArrivalFolder,
    onDismissArrival = ::onDismissArrival,
    onDismissAllArrivals = ::onDismissAllArrivals,
)

@Suppress("LongMethod")
@Composable
internal fun LibraryScreen(
    state: LibraryUiState,
    actions: LibraryActions,
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    @Suppress("UnusedParameter") onOpenSettings: () -> Unit = {},
    onOpenRemote: () -> Unit = {},
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
    onOpenFile: () -> Unit = {},
    onRescan: () -> Unit = {},
    showBottomBar: Boolean = true,
    bottomClearance: Dp? = null,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val config = LocalConfiguration.current
    val baseSuite = NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
    val suite = if (shouldUseNavigationRailForShortHeight(config.screenWidthDp, config.screenHeightDp)) {
        NavigationSuiteType.NavigationRail
    } else {
        baseSuite
    }
    val floating = showBottomBar && suite == NavigationSuiteType.NavigationBar
    val resolvedClearance = bottomClearance ?: if (floating) FloatingBarClearance else 0.dp
    val bodyContent: @Composable () -> Unit = {
        CompositionLocalProvider(LocalFloatingBarClearance provides resolvedClearance) {
            LibraryBody(
                state = state,
                actions = actions,
                onOpenBook = onOpenBook,
                onAddLocation = onAddLocation,
                onOpenRemote = onOpenRemote,
                onOpenRemoteFolder = onOpenRemoteFolder,
                onOpenFile = onOpenFile,
                onRescan = onRescan,
                remoteFirstHome = !showBottomBar,
            )
        }
    }
    if (!showBottomBar) {
        Box(modifier.fillMaxSize()) { bodyContent() }
        return
    }
    InkBackdrop(modifier.fillMaxSize()) {
        NavigationSuiteScaffold(
            layoutType = if (floating) NavigationSuiteType.None else suite,
            containerColor = Color.Transparent,
            navigationSuiteItems = {
                HomeSection.entries.forEach { section ->
                    val selected = section == state.section
                    item(
                        selected = selected,
                        onClick = {
                            if (!selected) haptics.select()
                            actions.onSectionChange(section)
                        },
                        icon = { Icon(section.icon(selected), contentDescription = null) },
                        label = { Text(section.label()) },
                    )
                }
                item(
                    selected = false,
                    onClick = {
                        haptics.select()
                        onOpenRemote()
                    },
                    icon = { Icon(Icons.Outlined.Cloud, contentDescription = null) },
                    label = { Text(stringResource(R.string.library_section_remote)) },
                )
            },
        ) {
            bodyContent()
        }
        if (floating) {
            FloatingNavBar(
                selected = state.section,
                onSelect = actions.onSectionChange,
                modifier = Modifier.align(Alignment.BottomCenter),
                onOpenRemote = onOpenRemote,
            )
        }
    }
}

@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryBody(
    state: LibraryUiState,
    actions: LibraryActions,
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit,
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
    remoteFirstHome: Boolean = true,
) {
    val snackbar = remember { SnackbarHostState() }
    val notice = state.message
    val noticeText = notice?.text()
    LaunchedEffect(notice) {
        if (notice == null || noticeText == null) return@LaunchedEffect
        snackbar.showSnackbar(noticeText)
        actions.onMessageShown()
    }
    var optionsSheetOpen by rememberSaveable { mutableStateOf(false) }
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var favoritesExpanded by rememberSaveable { mutableStateOf(false) }
    var openFavoriteSeries by rememberSaveable { mutableStateOf<String?>(null) }
    var clearHistoryOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.section) {
        if (state.section != HomeSection.COMICS) {
            favoritesExpanded = false
            openFavoriteSeries = null
        }
    }
    LaunchedEffect(state.query) {
        if (state.query.isNotEmpty()) searchActive = true
    }
    BackHandler(enabled = searchActive || favoritesExpanded || openFavoriteSeries != null) {
        when {
            searchActive -> {
                searchActive = false
                if (state.query.isNotEmpty()) actions.onQueryChange("")
            }
            openFavoriteSeries != null -> openFavoriteSeries = null
            favoritesExpanded -> favoritesExpanded = false
        }
    }
    val scroll = TopAppBarDefaults.enterAlwaysScrollBehavior()
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isRemoteHome = remoteFirstHome && state.section == HomeSection.COMICS
    val hasActiveFilter = state.readStatusFilter != ReadStatusFilter.ALL
    val showDisplayOptions = !isRemoteHome && !favoritesExpanded &&
        state.section != HomeSection.RECENT && state.showLibraryControls
    val hasHistoryBooks = state.allBooks.any { it.readState != ReadState.UNREAD || (it.lastReadAt ?: 0L) > 0L }
    val showClearHistory = !favoritesExpanded && state.section == HomeSection.RECENT && hasHistoryBooks
    val showRefreshUpdates = isRemoteHome && !favoritesExpanded
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = Color.Transparent,
        topBar = {
            CollapsingHeader(scroll) {
                AnimatedContent(
                    state.selectionActive,
                    transitionSpec = { fadeIn(Motion.enter()) togetherWith fadeOut(Motion.exit()) },
                    label = "bar",
                ) { selecting ->
                    if (selecting) {
                        SelectionTopBar(state, actions, onOpenBook = onOpenBook)
                    } else {
                        LibraryTopBar(
                            state = state,
                            actions = actions,
                            searchActive = searchActive,
                            favoritesExpanded = favoritesExpanded,
                            openFavoriteSeries = openFavoriteSeries,
                            isRemoteHome = isRemoteHome,
                            showDisplayOptions = showDisplayOptions,
                            showClearHistory = showClearHistory,
                            showRefreshUpdates = showRefreshUpdates,
                            hasActiveFilter = hasActiveFilter,
                            onBackFromFavorites = {
                                if (openFavoriteSeries != null) {
                                    openFavoriteSeries = null
                                } else {
                                    favoritesExpanded = false
                                }
                            },
                            onOpenSearch = { searchActive = true },
                            onCloseSearch = {
                                searchActive = false
                                if (state.query.isNotEmpty()) actions.onQueryChange("")
                            },
                            onOpenOptions = { optionsSheetOpen = true },
                            onOpenClearHistory = { clearHistoryOpen = true },
                            onRefreshUpdates = actions.onRefreshRemoteUpdates,
                        )
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            AnimatedContent(
                targetState = favoritesExpanded,
                transitionSpec = { Motion.directoryTransition(forward = targetState) },
                modifier = Modifier.fillMaxSize(),
                label = "favorites_hub",
            ) { expanded ->
                if (expanded) {
                    val context = RowContext(
                        selectionActive = state.selectionActive,
                        onOpen = { book -> onOpenBook(book.path) },
                        onToggleSelection = actions.onToggleSelection,
                        columns = state.grid.columnsFor(landscape),
                    )
                    val favSeries = openFavoriteSeries
                    if (favSeries != null) {
                        val issues = state.allBooks.filter {
                            it.isFavorite && (it.series == favSeries || it.collectionGroupName() == favSeries)
                        }
                        LibraryPane(
                            state = state.copy(section = HomeSection.FAVORITES, visibleBooks = issues),
                            context = context,
                            landscape = landscape,
                        )
                    } else {
                        FullFavoritesPane(
                            pinnedFolders = state.pinnedFolders,
                            favoriteFolders = state.favoriteFolders,
                            favoriteBooks = state.allBooks.filter { it.isFavorite },
                            filter = state.favoriteTypeFilter,
                            onFilterChange = actions.onFavoriteTypeFilterChange,
                            query = state.query,
                            context = context,
                            landscape = landscape,
                            grid = state.grid,
                            onOpenFolder = onOpenRemoteFolder,
                            onRemoveFavoriteFolder = actions.onRemoveFavoriteFolder,
                            onUnpinFolder = actions.onUnpinFolder,
                            onOpenSeries = { openFavoriteSeries = it },
                        )
                    }
                } else if (isRemoteHome) {
                    RemoteHomePane(
                        state = state,
                        landscape = landscape,
                        onOpenBook = onOpenBook,
                        onSeeHistory = { actions.onSectionChange(HomeSection.RECENT) },
                        onOpenRemote = onOpenRemote,
                        onOpenRemoteFolder = onOpenRemoteFolder,
                        onOpenAllFavorites = { favoritesExpanded = true },
                        onRefreshUpdates = actions.onRefreshRemoteUpdates,
                        onSelectArrivalFolder = actions.onSelectArrivalFolder,
                        onDismissArrival = actions.onDismissArrival,
                        onDismissAllArrivals = actions.onDismissAllArrivals,
                    )
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (state.showFavoriteTypeFilterRow) {
                            FavoriteTypeFilterRow(
                                selected = state.favoriteTypeFilter,
                                onSelect = actions.onFavoriteTypeFilterChange,
                            )
                        }
                        if (state.showSourceFilterRow) {
                            SourceFilterRow(state = state, onSelect = actions.onSourceFilterChange)
                        }
                        LibraryContent(
                            state = state,
                            actions = actions,
                            onOpenBook = onOpenBook,
                            onAddLocation = onAddLocation,
                            onOpenRemote = onOpenRemote,
                            onOpenRemoteFolder = onOpenRemoteFolder,
                            onOpenFile = onOpenFile,
                            onRescan = onRescan,
                            onOpenAllFavorites = { favoritesExpanded = true },
                            animateSectionSwitch = !remoteFirstHome,
                        )
                    }
                }
            }
        }
    }

    if (optionsSheetOpen) {
        LibraryOptionsSheet(
            state = state,
            actions = actions,
            landscape = landscape,
            onDismiss = { optionsSheetOpen = false },
        )
    }
    if (clearHistoryOpen) {
        ClearHistoryDialog(
            onClearFinishedOnly = {
                clearHistoryOpen = false
                actions.onClearHistory(true)
            },
            onClearAll = {
                clearHistoryOpen = false
                actions.onClearHistory(false)
            },
            onDismiss = { clearHistoryOpen = false },
        )
    }
}

private val HistoryStatusOptions = listOf(
    ReadStatusFilter.ALL,
    ReadStatusFilter.READING,
    ReadStatusFilter.FINISHED,
)

@Composable
private fun ReadStatusFilter.historyLabel(): String = when (this) {
    ReadStatusFilter.ALL -> stringResource(R.string.library_filter_all)
    ReadStatusFilter.READING -> stringResource(R.string.library_filter_reading)
    ReadStatusFilter.FINISHED -> stringResource(R.string.library_filter_finished)
    ReadStatusFilter.UNREAD -> stringResource(R.string.library_filter_unread)
}

@Composable
private fun ClearHistoryDialog(
    onClearFinishedOnly: () -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.library_history_clear_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.library_history_clear_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = onClearFinishedOnly,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.library_history_clear_finished))
                }
                OutlinedButton(
                    onClick = onClearAll,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.library_history_clear_all))
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
private fun LibraryTopBar(
    state: LibraryUiState,
    actions: LibraryActions,
    searchActive: Boolean,
    favoritesExpanded: Boolean,
    openFavoriteSeries: String?,
    isRemoteHome: Boolean,
    showDisplayOptions: Boolean,
    showClearHistory: Boolean,
    showRefreshUpdates: Boolean,
    hasActiveFilter: Boolean,
    onBackFromFavorites: () -> Unit,
    onOpenSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onOpenOptions: () -> Unit,
    onOpenClearHistory: () -> Unit,
    onRefreshUpdates: () -> Unit,
) {
    if (searchActive) {
        PageHeader(
            showDivider = true,
            title = {
                LibrarySearchField(state.query, actions.onQueryChange, Modifier.fillMaxWidth())
            },
            actions = {
                GlassIconButton(
                    onClick = onCloseSearch,
                    contentDescription = stringResource(R.string.library_search_clear),
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = null)
                }
            },
        )
        return
    }
    PageHeader(
        showDivider = true,
        navigation = {
            if (favoritesExpanded) {
                GlassIconButton(
                    onClick = onBackFromFavorites,
                    contentDescription = stringResource(R.string.library_favorites_back),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null)
                }
            }
        },
        title = {
            val titleText = when {
                favoritesExpanded -> openFavoriteSeries ?: stringResource(R.string.library_favorites_home_title)
                isRemoteHome -> stringResource(R.string.library_home_title)
                state.section == HomeSection.COMICS -> stringResource(R.string.library_shelf_title)
                state.section == HomeSection.RECENT -> stringResource(R.string.library_history_title)
                else -> state.section.label()
            }
            Crossfade(titleText, animationSpec = Motion.tabCrossfade(), label = "title") { shown ->
                PageTitle(shown)
            }
        },
        actions = {
            if (state.showLibraryControls || favoritesExpanded || isRemoteHome) {
                GlassIconButton(
                    onClick = onOpenSearch,
                    contentDescription = stringResource(R.string.library_search_hint),
                ) {
                    Icon(Icons.Outlined.Search, contentDescription = null)
                }
            }
            if (showRefreshUpdates) {
                GlassIconButton(
                    onClick = onRefreshUpdates,
                    enabled = !state.unreadSync.refreshing,
                    contentDescription = stringResource(R.string.library_home_refresh),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null)
                }
            }
            if (showDisplayOptions) {
                GlassIconButton(
                    onClick = onOpenOptions,
                    contentDescription = stringResource(R.string.library_options_open),
                    showBadge = hasActiveFilter,
                ) {
                    Icon(Icons.Outlined.Tune, contentDescription = null)
                }
            }
            if (showClearHistory) {
                GlassIconButton(
                    onClick = onOpenClearHistory,
                    contentDescription = stringResource(R.string.library_history_clear),
                ) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = null)
                }
            }
        },
    )
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun LibraryContent(
    state: LibraryUiState,
    actions: LibraryActions,
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit,
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
    onOpenAllFavorites: () -> Unit,
    animateSectionSwitch: Boolean = true,
) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val error = state.error
    if (error != null) {
        LibraryErrorState(error)
        return
    }
    val keepHistoryPager = state.section == HomeSection.RECENT &&
        state.query.isBlank() &&
        state.sectionBooks.isNotEmpty()
    if (state.emptyReason != LibraryEmptyReason.NONE && !keepHistoryPager) {
        LibraryEmptyState(
            reason = state.emptyReason,
            section = state.section,
            query = state.query,
            onAddLocation = onAddLocation,
            onOpenFile = onOpenFile,
            onRescan = onRescan,
            onOpenRemote = onOpenRemote,
            onBrowseLibrary = { actions.onSectionChange(HomeSection.COMICS) },
            sourceFilter = state.sourceFilter,
        )
        return
    }
    val context = RowContext(
        selectionActive = state.selectionActive,
        onOpen = { book -> onOpenBook(book.path) },
        onToggleSelection = actions.onToggleSelection,
        columns = state.grid.columnsFor(landscape),
    )
    if (!animateSectionSwitch) {
        SeriesOrShelf(
            state = state,
            context = context,
            landscape = landscape,
            actions = actions,
            onSeeAll = { actions.onSectionChange(HomeSection.RECENT) },
            onOpenAllFavorites = onOpenAllFavorites,
            onOpenRemoteFolder = onOpenRemoteFolder,
        )
        return
    }
    AnimatedContent(
        targetState = state,
        contentKey = { it.section },
        transitionSpec = {
            fadeIn(Motion.tabCrossfade()) togetherWith fadeOut(Motion.tabCrossfade())
        },
        modifier = Modifier.fillMaxSize(),
        label = "tab",
    ) { shown ->
        SeriesOrShelf(
            state = shown,
            context = context,
            landscape = landscape,
            actions = actions,
            onSeeAll = { actions.onSectionChange(HomeSection.RECENT) },
            onOpenAllFavorites = onOpenAllFavorites,
            onOpenRemoteFolder = onOpenRemoteFolder,
        )
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun SeriesOrShelf(
    state: LibraryUiState,
    context: RowContext,
    landscape: Boolean,
    actions: LibraryActions,
    onSeeAll: () -> Unit,
    onOpenAllFavorites: () -> Unit,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit,
) {
    var openSeries by rememberSaveable(state.section) { mutableStateOf<String?>(null) }
    val series = openSeries
    AnimatedContent(
        series,
        transitionSpec = { fadeIn(Motion.enter()) togetherWith fadeOut(Motion.exit()) },
        label = "series",
    ) { shown ->
        if (shown == null) {
            if (state.section == HomeSection.RECENT && state.query.isBlank()) {
                HistoryPagerPane(
                    state = state,
                    context = context,
                    landscape = landscape,
                    actions = actions,
                    onSeeAll = onSeeAll,
                    onOpenSeries = { openSeries = it },
                    onOpenAllFavorites = onOpenAllFavorites,
                    onOpenRemoteFolder = onOpenRemoteFolder,
                )
            } else {
                LibraryPane(
                    state = state,
                    context = context,
                    landscape = landscape,
                    onSeeAll = onSeeAll,
                    onOpenSeries = { openSeries = it },
                    onOpenAllFavorites = onOpenAllFavorites,
                    onShelfGroupModeChange = actions.onShelfGroupModeChange,
                    onToggleFavoriteBook = actions.onToggleFavoriteBook,
                    onMarkBookRead = actions.onMarkBookRead,
                    onOpenRemoteFolder = onOpenRemoteFolder,
                    onRemoveFavoriteFolder = actions.onRemoveFavoriteFolder,
                )
            }
        } else {
            BackHandler(enabled = openSeries != null) { openSeries = null }
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = Space.Tight),
                ) {
                    IconButton(onClick = { openSeries = null }) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.library_series_back),
                        )
                    }
                    Text(
                        shown,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val issues = state.visibleBooks.filter {
                    it.series == shown || it.collectionGroupName() == shown
                }
                LibraryPane(state.copy(visibleBooks = issues), context, landscape)
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun HistoryPagerPane(
    state: LibraryUiState,
    context: RowContext,
    landscape: Boolean,
    actions: LibraryActions,
    onSeeAll: () -> Unit,
    onOpenSeries: (String) -> Unit,
    onOpenAllFavorites: () -> Unit,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit,
) {
    val activeFilter = if (state.readStatusFilter in HistoryStatusOptions) {
        state.readStatusFilter
    } else {
        ReadStatusFilter.ALL
    }
    val initialIndex = HistoryStatusOptions.indexOf(activeFilter).coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = initialIndex) { HistoryStatusOptions.size }
    val scope = rememberCoroutineScope()

    LaunchedEffect(activeFilter) {
        val target = HistoryStatusOptions.indexOf(activeFilter).coerceAtLeast(0)
        if (pagerState.currentPage != target && !pagerState.isScrollInProgress) {
            pagerState.animateScrollToPage(target)
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.collect { page ->
            val next = HistoryStatusOptions.getOrNull(page) ?: return@collect
            if (next != state.readStatusFilter) {
                actions.onReadStatusFilterChange(next)
            }
        }
    }

    val baseHistory = remember(state.sectionBooks, state.sourceFilter) {
        state.sectionBooks
            .filterBySource(state.sourceFilter)
            .sortedByDescending { it.lastReadAt ?: 0L }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ReadingStatsRow(Modifier.padding(bottom = Space.Gap))
        GlassSegmentedBar(
            options = HistoryStatusOptions,
            selected = HistoryStatusOptions[pagerState.currentPage],
            labelOf = { it.historyLabel() },
            onSelect = { chosen ->
                val idx = HistoryStatusOptions.indexOf(chosen).coerceAtLeast(0)
                actions.onReadStatusFilterChange(chosen)
                scope.launch { pagerState.animateScrollToPage(idx) }
            },
            scrollPosition = { pagerState.currentPage + pagerState.currentPageOffsetFraction },
            modifier = Modifier.padding(
                start = Space.Edge,
                end = Space.Edge,
                bottom = Space.Gap,
            ),
        )
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { page ->
            val pageFilter = HistoryStatusOptions[page]
            val pageBooks = remember(baseHistory, pageFilter) {
                baseHistory.filterByReadStatus(pageFilter)
            }
            if (pageBooks.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.library_empty_recent_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            } else {
                LibraryPane(
                    state = state.copy(visibleBooks = pageBooks, readStatusFilter = pageFilter),
                    context = context,
                    landscape = landscape,
                    onSeeAll = onSeeAll,
                    onOpenSeries = onOpenSeries,
                    onOpenAllFavorites = onOpenAllFavorites,
                    onShelfGroupModeChange = actions.onShelfGroupModeChange,
                    onToggleFavoriteBook = actions.onToggleFavoriteBook,
                    onMarkBookRead = actions.onMarkBookRead,
                    onOpenRemoteFolder = onOpenRemoteFolder,
                    onRemoveFavoriteFolder = actions.onRemoveFavoriteFolder,
                )
            }
        }
    }
}

private const val SHORT_LANDSCAPE_HEIGHT_DP = 500

/**
 * Uses a side [NavigationSuiteType.NavigationRail] on short landscape phone viewports so the
 * floating bottom bar never consumes vertical shelf height (#29).
 */
internal fun shouldUseNavigationRailForShortHeight(screenWidthDp: Int, screenHeightDp: Int): Boolean =
    screenHeightDp < SHORT_LANDSCAPE_HEIGHT_DP && screenWidthDp > screenHeightDp
