package com.absolutex.feature.library

import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.animation.AnimatedContent
import com.absolutex.core.ui.rememberHaptics
import com.absolutex.core.ui.Motion
import com.absolutex.core.ui.A11y
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.foundation.layout.size
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandVertically
import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedVisibility
import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.absolutex.core.scan.SortKey
import com.absolutex.core.ui.AsciiTitle
import com.absolutex.core.ui.PageHeader

/**
 * The library screen.
 *
 * The one public entry point of this module — navigation is wired by :app, which is why this
 * takes plain callbacks rather than a NavController.
 *
 * @param onOpenBook handed the absolute path of the book to open.
 * @param onAddLocation invoked from the empty state a fresh install sees; the storage-location
 *   picker lives outside this module.
 * @param onOpenFile launches the single-file picker, from the top bar and the first-run empty
 *   state. What happens to the picked file is the host's: it opens it the way it opens any book.
 * @param onRescan re-reads the saved folders, from the "no books found" and "couldn't read" states.
 * @param onOpenSettings the library's way in to the settings screen. Until this existed the only
 *   navigation to it was from the reader chrome, so a fresh install with an empty library could
 *   not reach settings at all — and therefore could not add a storage location from there, change
 *   a preference, or open the remote servers list.
 */
@Composable
fun LibraryRoute(
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenRemote: () -> Unit = {},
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
    val onLayoutChange: (BrowseLayout) -> Unit,
    val onSortChange: (SortKey) -> Unit,
    val onGridColumns: (Boolean, Int) -> Unit,
    val onToggleSelection: (String) -> Unit,
    val onClearSelection: () -> Unit,
    val onSelectAll: () -> Unit,
    val onBatch: (BatchAction) -> Unit,
    val onMessageShown: () -> Unit,
)

internal fun LibraryViewModel.actions() = LibraryActions(
    onQueryChange = ::onQueryChange,
    onSectionChange = ::onSectionChange,
    onSourceFilterChange = ::onSourceFilterChange,
    onLayoutChange = ::onLayoutChange,
    onSortChange = ::onSortChange,
    onGridColumns = ::onGridColumnsChange,
    onToggleSelection = ::onToggleSelection,
    onClearSelection = ::onClearSelection,
    onSelectAll = ::onSelectAllVisible,
    onBatch = ::onBatch,
    onMessageShown = ::onMessageShown,
)

@Composable
internal fun LibraryScreen(
    state: LibraryUiState,
    actions: LibraryActions,
    onOpenBook: (String) -> Unit,
    onAddLocation: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenRemote: () -> Unit = {},
    onOpenFile: () -> Unit = {},
    onRescan: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    // §7: one declaration adapts to bottom bar, rail or drawer across phone, tablet and foldable.
    // Where it would be a bottom bar (a phone), the floating capsule stands in for it instead.
    val suite = NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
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
        },
    ) {
        CompositionLocalProvider(LocalFloatingBarClearance provides if (floating) FloatingBarClearance else 0.dp) {
            LibraryBody(state, actions, onOpenBook, onAddLocation, onOpenSettings, onOpenRemote, onOpenFile, onRescan)
        }
    }
    if (floating) {
        FloatingNavBar(state.section, actions.onSectionChange, Modifier.align(Alignment.BottomCenter))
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
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    // Resolved here and not inside the effect: the words are a string resource, and the effect's
    // block is not @Composable. Keyed on the notice itself rather than its text, so two identical
    // messages in a row both show.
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
                        SelectionTopBar(state, actions)
                    } else {
                        LibraryTopBar(state.section, onOpenSettings, onOpenRemote, onOpenFile)
                    }
                }
                LibraryControls(state, actions)
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        // Scaffold consumes the system bars for us; the app draws edge to edge (§7).
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            // Keep source filters visible even when a filter yields zero items so the user can always tap back to All.
            if (!state.loading && state.error == null && state.hasLocations && state.allBooks.isNotEmpty()) {
                SourceFilterRow(state = state, onSelect = actions.onSourceFilterChange)
            }
            LibraryContent(state, actions, onOpenBook, onAddLocation, onOpenFile, onRescan)
        }
    }
}

/**
 * The title, and the open-file and settings buttons at its end, on the [PageHeader] grid the
 * search row beneath shares: open-file sits over sort and settings over view. The TopAppBar this
 * replaced insets its actions 4 dp more, which put the pair 12 dp from the edge and off the row.
 */
@Composable
private fun LibraryTopBar(
    section: HomeSection,
    onOpenSettings: () -> Unit,
    onOpenRemote: () -> Unit,
    onOpenFile: () -> Unit,
) {
    PageHeader(
        title = {
            // The section name is the title; it cross-fades rather than jumping.
            Crossfade(section, animationSpec = Motion.enter(), label = "title") { shown ->
                AsciiTitle(shown.label(), fallback = MaterialTheme.typography.headlineMedium)
            }
        },
        actions = {
            // Icon-only controls, so the description is the only thing a screen reader has to go
            // on. Tonal and full-size so each reads as a button, not a stray glyph.
            FilledTonalIconButton(onClick = onOpenRemote, modifier = Modifier.size(A11y.MinTouchTarget)) {
                Icon(
                    imageVector = Icons.Outlined.Cloud,
                    contentDescription = stringResource(R.string.library_open_remote),
                )
            }
            FilledTonalIconButton(onClick = onOpenFile, modifier = Modifier.size(A11y.MinTouchTarget)) {
                // An open folder, not FileOpen: that glyph is a page with a cursor, which read as
                // the Documents tab's page icon in the bar below.
                Icon(
                    imageVector = Icons.Outlined.FolderOpen,
                    contentDescription = stringResource(R.string.library_open_file),
                )
            }
            FilledTonalIconButton(onClick = onOpenSettings, modifier = Modifier.size(A11y.MinTouchTarget)) {
                Icon(
                    imageVector = Icons.Outlined.Settings,
                    contentDescription = stringResource(R.string.library_open_settings),
                )
            }
        },
    )
}

@Composable
private fun LibraryControls(state: LibraryUiState, actions: LibraryActions) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    // One line: the search field takes the width, sort and view sit at its end.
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
    onOpenFile: () -> Unit,
    onRescan: () -> Unit,
) {
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val error = state.error
    if (error != null) {
        // A database failure replaces the whole surface, including the empty state: "nothing here
        // yet" over a library that could not be read is a different claim, and a false one.
        LibraryErrorState(error)
        return
    }
    if (state.emptyReason != LibraryEmptyReason.NONE) {
        LibraryEmptyState(state.emptyReason, state.section, state.query, onAddLocation, onOpenFile, onRescan)
        return
    }
    // Built rather than remembered: it is three fields, and a remember keyed on only some of
    // the lambdas it captures is how a stale callback survives a recomposition.
    val context = RowContext(
        selectionActive = state.selectionActive,
        onOpen = { book -> onOpenBook(book.path) },
        onToggleSelection = actions.onToggleSelection,
        columns = state.grid.columnsFor(landscape),
    )
    // Material fade-through between tabs: the old tab fades out fast, the new one fades in just
    // after, and each renders its own state — the outgoing grid never flashes the new tab's books.
    // Each tab also starts at its own top rather than inheriting the last tab's scroll offset.
    AnimatedContent(
        targetState = state,
        contentKey = { it.section },
        transitionSpec = {
            fadeIn(tween(Motion.MEDIUM_MS, delayMillis = Motion.SHORT_MS / 2)) togetherWith
                fadeOut(tween(Motion.SHORT_MS))
        },
        modifier = Modifier.fillMaxSize(),
        label = "tab",
    ) { shown ->
        SeriesOrShelf(shown, context, landscape, onSeeAll = { actions.onSectionChange(HomeSection.RECENT) })
    }
}

/**
 * The shelf, or one series opened from it: a back arrow and the series' name over its issues.
 * Back (the arrow or the system gesture) returns to the shelf. Keyed on the tab, so another tab
 * never opens on a series left open in this one.
 */
@Composable
private fun SeriesOrShelf(
    state: LibraryUiState,
    context: RowContext,
    landscape: Boolean,
    onSeeAll: () -> Unit,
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
                LibraryPane(state, context, landscape, onSeeAll = onSeeAll, onOpenSeries = { openSeries = it })
            }
        } else {
            BackHandler { openSeries = null }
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
