package com.inkvault.feature.library

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inkvault.core.scan.SortKey
import com.inkvault.core.ui.A11y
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
) {
    val viewModel: LibraryViewModel = hiltViewModel()
    val live by viewModel.ui.collectAsStateWithLifecycle()
    // Paused (a book open over the library), the screen keeps its last state instead of following
    // the feed: every page the reader saves changes a progress row, and each would otherwise
    // recompose a grid nobody can see. Unpausing picks up everything that changed meanwhile.
    var frozen by remember { mutableStateOf(live) }
    if (!paused) frozen = live
    val state = if (paused) frozen else live
    val actions = remember(viewModel) { viewModel.actions() }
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
)

@Suppress("LongMethod")
@Composable
internal fun LibraryScreen(
    state: LibraryUiState,
    actions: LibraryActions,
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenRemote: () -> Unit = {},
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit = { _, _ -> },
    onOpenFile: () -> Unit = {},
    onRescan: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    // §7: one declaration adapts to bottom bar, rail or drawer across phone, tablet and foldable.
    // Where it would be a bottom bar (a phone), the floating capsule stands in for it instead.
    val config = LocalConfiguration.current
    val baseSuite = NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
    val suite = if (shouldUseNavigationRailForShortHeight(config.screenWidthDp, config.screenHeightDp)) {
        NavigationSuiteType.NavigationRail
    } else {
        baseSuite
    }
    val floating = suite == NavigationSuiteType.NavigationBar
    Box(modifier) {
        NavigationSuiteScaffold(
            layoutType = if (floating) NavigationSuiteType.None else suite,
            navigationSuiteItems = {
                HomeSection.entries.forEach { section ->
                    val selected = section == state.section
                    item(
                        selected = selected,
                        onClick = {
                            if (!selected) haptics.select()
                            actions.onSectionChange(section)
                        },
                        // The label names the tab for TalkBack, so the icon is decoration.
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
            CompositionLocalProvider(LocalFloatingBarClearance provides if (floating) FloatingBarClearance else 0.dp) {
                LibraryBody(
                    state = state,
                    actions = actions,
                    onOpenBook = onOpenBook,
                    onAddLocation = onAddLocation,
                    onOpenSettings = onOpenSettings,
                    onOpenRemote = onOpenRemote,
                    onOpenRemoteFolder = onOpenRemoteFolder,
                    onOpenFile = onOpenFile,
                    onRescan = onRescan,
                )
            }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryBody(
    state: LibraryUiState,
    actions: LibraryActions,
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenRemoteFolder: (serverId: String, path: String) -> Unit,
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    val notice = state.message
    val noticeText = notice?.text()
    LaunchedEffect(notice) {
        if (notice == null || noticeText == null) return@LaunchedEffect
        snackbar.showSnackbar(noticeText)
        actions.onMessageShown()
    }
    val scroll = TopAppBarDefaults.enterAlwaysScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            CollapsingHeader(scroll) {
                // Selection swaps the bar in place — no second bar pushing the list down.
                AnimatedContent(
                    state.selectionActive,
                    transitionSpec = { fadeIn(Motion.enter()) togetherWith fadeOut(Motion.exit()) },
                    label = "bar",
                ) { selecting ->
                    if (selecting) {
                        SelectionTopBar(state, actions, onOpenBook = onOpenBook)
                    } else {
                        LibraryTopBar(state.section, onOpenSettings, onOpenRemote, onOpenFile)
                    }
                }
                AnimatedVisibility(
                    visible = state.showLibraryControls,
                    enter = expandVertically(Motion.enter()) + fadeIn(Motion.enter()),
                    exit = shrinkVertically(Motion.exit()) + fadeOut(Motion.exit()),
                ) {
                    LibraryControls(state, actions)
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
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
                state, actions, onOpenBook, onAddLocation, onOpenRemote, onOpenRemoteFolder, onOpenFile, onRescan,
            )
        }
    }
}

@Composable
private fun LibraryTopBar(
    section: HomeSection,
    onOpenSettings: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenFile: () -> Unit,
) {
    PageHeader(
        title = {
            Crossfade(section, animationSpec = Motion.tabCrossfade(), label = "title") { shown ->
                PageTitle(shown.label())
            }
        },
        actions = {
            val tint = MaterialTheme.colorScheme.onSurfaceVariant
            IconButton(onClick = onOpenRemote, modifier = Modifier.size(A11y.MinTouchTarget)) {
                Icon(
                    imageVector = Icons.Outlined.Cloud,
                    contentDescription = stringResource(R.string.library_open_remote),
                    tint = tint,
                )
            }
            IconButton(onClick = onOpenFile, modifier = Modifier.size(A11y.MinTouchTarget)) {
                Icon(
                    imageVector = Icons.Outlined.FolderOpen,
                    contentDescription = stringResource(R.string.library_open_file),
                    tint = tint,
                )
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(A11y.MinTouchTarget)) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = stringResource(R.string.library_open_settings),
                    tint = tint,
                )
            }
        },
    )
}

@Composable
private fun LibraryControls(state: LibraryUiState, actions: LibraryActions) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    Row(
        modifier = Modifier.padding(horizontal = Space.Edge).padding(bottom = Space.Gap),
        horizontalArrangement = Arrangement.spacedBy(Space.Gap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LibrarySearchField(state.query, actions.onQueryChange, Modifier.weight(1f))
        BrowseMenus(state, actions, landscape)
    }
}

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
) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val error = state.error
    if (error != null) {
        LibraryErrorState(error)
        return
    }
    if (state.emptyReason != LibraryEmptyReason.NONE) {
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
            shown,
            context,
            landscape,
            actions = actions,
            onSeeAll = { actions.onSectionChange(HomeSection.RECENT) },
            onOpenRemoteFolder = onOpenRemoteFolder,
        )
    }
}

@Composable
private fun SeriesOrShelf(
    state: LibraryUiState,
    context: RowContext,
    landscape: Boolean,
    actions: LibraryActions,
    onSeeAll: () -> Unit,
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
            Column {
                if (state.section == HomeSection.RECENT && state.query.isBlank()) {
                    ReadingStatsRow(Modifier.padding(bottom = Space.Gap))
                }
                LibraryPane(
                    state,
                    context,
                    landscape,
                    onSeeAll = onSeeAll,
                    onOpenSeries = { openSeries = it },
                    onOpenRemoteFolder = onOpenRemoteFolder,
                    onUnpinFolder = actions.onUnpinFolder,
                    onRenamePinnedFolder = actions.onRenamePinnedFolder,
                    onToggleMountPinnedFolder = actions.onToggleMountPinnedFolder,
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
                val issues = state.visibleBooks.filter { it.series == shown }
                LibraryPane(state.copy(visibleBooks = issues), context, landscape)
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
