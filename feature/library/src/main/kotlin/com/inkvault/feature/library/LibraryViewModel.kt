package com.inkvault.feature.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.inkvault.core.scan.LibraryChange
import com.inkvault.core.scan.LibraryWatcher
import android.util.Log
import com.inkvault.core.scan.SortKey
import com.inkvault.core.data.LibraryRepository
import com.inkvault.core.data.RemoteUnreadSyncEngine
import com.inkvault.core.data.ScanStatus
import com.inkvault.core.data.WatchedFolderKey
import com.inkvault.core.data.attributeToDeepestWatchedFolder
import com.inkvault.core.data.normalizeRemoteFolderPath
import com.inkvault.core.data.runCatchingCancellable
import com.inkvault.core.data.settings.AppPrefsSource
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Optional
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/**
 * Drives the library screens.
 *
 * Holds no rendering logic and no Room types: it moves [LibraryFeed] output into
 * [LibraryUiState] and applies the user's intents. Everything worth asserting about — ordering,
 * section membership, selection, empty states — lives in the plain-Kotlin state layer next door
 * and is unit-tested there, which is also why this class stays as thin as it is.
 *
 * It is the only place that calls [recomputed], which is what keeps a checkbox tap from
 * re-filtering and re-sorting the library.
 */
private const val TAG = "LibraryViewModel"

/**
 * The real watcher factory, shared by the constructor's default (for plain Kotlin callers, tests
 * included) and [LibraryFeedModule]'s `@Provides` (for Hilt, which calls the constructor with
 * every argument and never sees a Kotlin default) — one implementation, not two to keep in sync.
 */
internal fun defaultWatcherFactory(): (File) -> Flow<LibraryChange> = { root ->
    LibraryWatcher(roots = listOf(root), debounceMs = LibraryWatcher.DEBOUNCE_MS).watch()
}

@HiltViewModel
internal class LibraryViewModel @Inject constructor(
    private val feed: LibraryFeed,
    private val repository: LibraryRepository,
    private val prefs: AppPrefsSource,
    private val watcherFactory: @JvmSuppressWildcards (File) -> Flow<LibraryChange> = defaultWatcherFactory(),
    // Last, with a default, so callers that never care about scans (every test but one) stay as
    // they were. Hilt ignores the default and injects the app's one ScanStatus.
    private val scanStatus: ScanStatus = ScanStatus(),
    private val remoteUnreadSync: Optional<RemoteUnreadSyncEngine> = Optional.empty(),
) : ViewModel() {

    private val _ui = MutableStateFlow(LibraryUiState.Initial.copy(capabilities = feed.capabilities))
    val ui: StateFlow<LibraryUiState> = _ui.asStateFlow()

    /** The unfiltered library, kept so clearing the query does not need a round trip. */
    private var everything: List<LibraryBookUi> = emptyList()
    private var searchJob: Job? = null

    init {
        // Live library updates (§5.1): filesystem events coalesced by the watcher feed Room,
        // which re-emits through [LibraryFeed.observeBooks] without a manual rescan.
        // The collector lives in [viewModelScope] and dies with the screen; a single rescan
        // job prevents a burst from queuing rescan behind rescan.
        // The watcher observer: coalesced events feed the repository, which updates Room;
        // the feed's observeBooks picks up Room changes automatically. A single rescan job
        // prevents a burst from queuing rescan behind rescan (§5.1 live updates).
        // SAF tree Uris (content://...) have no filesystem path and cannot be watched by a
        // File-based watcher. Only file-system locations reach the watcher; SAF trees refresh
        // through rescan-on-demand rather than live events (§5.1 live updates).
        //
        // watchRoot is local, not a member: one non-cancellation failure must not end live
        // updates for the rest of the session, so a failure is logged and the loop keeps
        // collecting — a single bad event (a transient I/O error, say) does not take the
        // watcher down with it.
        suspend fun watchRoot(root: File) {
            watcherFactory(root).collect { change ->
                runCatchingCancellable {
                    repository.applyChange(change, root)
                }.onFailure { error ->
                    if (error is Exception && error !is CancellationException) {
                        Log.w(TAG, "live update failed for $root", error)
                    }
                }
            }
        }
        viewModelScope.launch {
            prefs.appPrefs.map { it.showContinueReading to it.showPinnedFolders }.distinctUntilChanged()
                .collect { (showContinue, showPinned) ->
                    _ui.update { it.copy(showContinueReading = showContinue, showPinnedFolders = showPinned) }
                }
        }
        viewModelScope.launch {
            feed.observePinnedFolders().collect { pinned ->
                _ui.update { it.copy(pinnedFolders = pinned) }
            }
        }
        viewModelScope.launch {
            feed.observeFavoriteFolders().collect { favFolders ->
                _ui.update { it.copy(favoriteFolders = favFolders) }
            }
        }
        viewModelScope.launch {
            combine(
                feed.observeRemoteArrivals(),
                feed.observeProgressKeys(),
                feed.observePinnedFolders(),
                feed.observeFavoriteFolders(),
            ) { arrivals, progressKeys, pinned, favs ->
                val mergedFolders = mergeQuickFolders(pinned, favs)
                val watchedKeys = mergedFolders.map { WatchedFolderKey(it.serverId, it.path) }
                val folderInfoByKey = mergedFolders.associateBy {
                    it.serverId to normalizeRemoteFolderPath(it.path)
                }
                arrivals.mapNotNull { item ->
                    if (item.contentKey in progressKeys) return@mapNotNull null
                    val attr = attributeToDeepestWatchedFolder(item.serverId, item.path, watchedKeys)
                        ?: return@mapNotNull null
                    val info = folderInfoByKey[attr.serverId to attr.normalizedPath]
                    val ext = item.name.substringAfterLast('.', "").lowercase()
                    RemoteArrivalUi(
                        serverId = item.serverId,
                        path = item.path,
                        readerUri = item.readerUri,
                        contentKey = item.contentKey,
                        displayName = RoomLibraryFeed.stripKnownContainerExtension(item.name),
                        format = ext,
                        sizeBytes = item.sizeBytes,
                        discoveredAtMs = item.discoveredAtMs,
                        folderPath = attr.normalizedPath,
                        folderLabel = info?.displayName
                            ?: attr.normalizedPath.substringAfterLast('/').ifEmpty { "/" },
                        serverLabel = info?.serverLabel.orEmpty(),
                    )
                }
            }.collect { mapped ->
                _ui.update { state ->
                    val validKeys = mapped.mapTo(HashSet()) { it.folderKey }
                    val keptFilter = state.selectedArrivalFolderKey?.takeIf { it in validKeys }
                    state.copy(
                        remoteArrivals = mapped,
                        selectedArrivalFolderKey = keptFilter,
                    )
                }
            }
        }
        remoteUnreadSync.orElse(null)?.let { engine ->
            viewModelScope.launch {
                engine.state.collect { syncState ->
                    _ui.update { it.copy(unreadSync = syncState) }
                }
            }
            viewModelScope.launch {
                runCatchingCancellable { engine.refreshIfStale(force = false) }
            }
        }
        viewModelScope.launch {
            prefs.appPrefs.map { it.locations }.distinctUntilChanged().collectLatest { locations ->
                val fileRoots = locations.filterNot { it.startsWith("content:") || it.startsWith("android:") }
                    .mapNotNull { path ->
                        runCatchingCancellable { File(path) }
                            .getOrNull()?.takeIf { it.exists() && it.isDirectory }
                    }
                // coroutineScope, not a bare launch per root: a bare launch here has no receiver
                // of its own, so it would resolve to the outer viewModelScope.launch above and
                // outlive collectLatest's per-emission cancellation. Nesting the per-root
                // launches inside this coroutineScope makes them children of the action lambda
                // collectLatest actually cancels, so a locations change tears the old watchers
                // down instead of letting them accumulate.
                coroutineScope {
                    fileRoots.forEach { root ->
                        launch { watchRoot(root) }
                    }
                }
            }
        }
        viewModelScope.launch {
            combine(
                feed.observeBooks(),
                prefs.appPrefs.map { it.locations }.distinctUntilChanged(),
                scanStatus.state,
                feed.observeHasRemoteServers(),
            ) { books, locations, scan, hasRemoteServers ->
                LibrarySnapshot(books, locations, scan, hasRemoteServers)
            }
                .catch { _ui.update { it.copy(loading = false, error = LibraryNotice.LoadFailed) } }
                .collect { snapshot ->
                    // Only a new book list re-sorts the library: a scan starting or finishing
                    // re-emits the same list, and must not cost a sort of 5,000 books.
                    val booksChanged = snapshot.books !== everything
                    everything = snapshot.books
                    _ui.update { state ->
                        // Re-derived from every emission. The folder answer comes from the saved
                        // locations, not the books: a folder that holds nothing is still a folder.
                        val next = state.copy(
                            loading = false,
                            hasLocations = snapshot.hasLocations,
                            hasRemoteServers = snapshot.hasRemoteServers,
                            scanning = snapshot.scanning,
                            scanFailed = snapshot.scanFailed,
                            error = null,
                        )
                        // Keep search membership stable, but refresh facts on its existing cards.
                        if (booksChanged) {
                            val byPath = snapshot.books.associateBy { it.path }
                            val refreshed = if (state.query.isBlank()) snapshot.books else
                                state.allBooks.map { byPath[it.path] ?: it }
                            next.copy(allBooks = refreshed).recomputed()
                        } else {
                            next
                        }
                    }
                }
        }
    }

    /**
     * Search as you type (§5.1).
     *
     * The query text lands in state immediately so the field never lags a keypress, while the
     * lookup itself is debounced and cancellable — one search per pause, not one per character.
     *
     * The selection is cleared first, because a query narrows what is on screen: keeping a tick on
     * a row that no longer matches means the next Mark read acts on books the user cannot see.
     */
    fun onQueryChange(query: String) {
        _ui.update { it.clearSelection().copy(query = query) }
        search(query, debounce = true)
    }

    fun onSectionChange(section: HomeSection) {
        // Leaving a section with rows ticked would strand a selection the user can no longer see.
        _ui.update { it.clearSelection().copy(section = section).recomputed() }
    }

    fun onReadStatusFilterChange(filter: ReadStatusFilter) {
        _ui.update { it.copy(readStatusFilter = filter).recomputed() }
    }

    fun onSourceFilterChange(filter: LibrarySourceFilter) {
        _ui.update { it.clearSelection().copy(sourceFilter = filter).recomputed() }
    }

    fun onLayoutChange(layout: BrowseLayout) = _ui.update { it.copy(layout = layout) }

    fun onSortChange(key: SortKey) = _ui.update { it.copy(sort = it.sort.select(key)).recomputed() }

    fun onGridColumnsChange(landscape: Boolean, columns: Int) = _ui.update {
        it.copy(grid = it.grid.withColumns(landscape, columns))
    }

    fun onToggleSelection(path: String) = _ui.update { it.toggleSelection(path) }

    fun onClearSelection() = _ui.update { it.clearSelection() }

    fun onSelectAllVisible() = _ui.update { it.selectAllVisible() }

    fun onMessageShown() = _ui.update { it.copy(message = null) }

    fun onFavoriteTypeFilterChange(filter: FavoriteTypeFilter) =
        _ui.update { it.copy(favoriteTypeFilter = filter) }

    fun onShelfGroupModeChange(mode: ShelfGroupMode) =
        _ui.update { it.copy(shelfGroupMode = mode) }

    fun onRefreshRemoteUpdates(force: Boolean = true) {
        val engine = remoteUnreadSync.orElse(null) ?: return
        viewModelScope.launch {
            runCatchingCancellable { engine.refreshIfStale(force = force) }
        }
    }

    fun onSelectArrivalFolder(folderKey: String?) {
        _ui.update { it.copy(selectedArrivalFolderKey = folderKey) }
    }

    fun onDismissArrival(serverId: String, path: String) {
        val engine = remoteUnreadSync.orElse(null) ?: return
        viewModelScope.launch {
            runCatchingCancellable { engine.dismissArrival(serverId, path) }
        }
    }

    fun onDismissAllArrivals() {
        val engine = remoteUnreadSync.orElse(null) ?: return
        viewModelScope.launch {
            runCatchingCancellable { engine.dismissAllArrivals() }
        }
    }

    fun onToggleFavoriteBook(path: String, currentlyFavorite: Boolean) {
        viewModelScope.launch {
            runCatchingCancellable { feed.setFavorite(setOf(path), favorite = !currentlyFavorite) }
        }
    }

    fun onMarkBookRead(path: String, read: Boolean) {
        viewModelScope.launch {
            runCatchingCancellable { feed.setRead(setOf(path), read = read) }
        }
    }

    fun onClearHistory(finishedOnly: Boolean) {
        val targets = everything
            .inSection(HomeSection.RECENT)
            .filter { !finishedOnly || it.readState == ReadState.FINISHED }
            .mapTo(LinkedHashSet()) { it.path }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            val notice = runCatchingCancellable { feed.setRead(targets, read = false) }
                .getOrElse { LibraryNotice.BatchFailed }
            _ui.update { it.copy(message = notice) }
        }
    }

    fun onUnpinFolder(serverId: String, path: String) {
        viewModelScope.launch { runCatchingCancellable { feed.unpinRemoteFolder(serverId, path) } }
    }

    fun onRenamePinnedFolder(serverId: String, path: String, newAlias: String) {
        viewModelScope.launch { runCatchingCancellable { feed.renamePinnedFolder(serverId, path, newAlias) } }
    }

    fun onToggleMountPinnedFolder(serverId: String, path: String, label: String) {
        viewModelScope.launch {
            runCatchingCancellable { feed.toggleMountRemoteFolder(serverId, path, label) }
        }
    }

    fun onRemoveFavoriteFolder(serverId: String, path: String) {
        viewModelScope.launch { runCatchingCancellable { feed.removeFavoriteFolder(serverId, path) } }
    }

    /**
     * Runs a batch action over the selection and reports what actually happened.
     *
     * The selection is cleared only on success: leaving it intact after a refusal means the user
     * can act on the same books again without re-picking them.
     */
    fun onBatch(action: BatchAction) {
        val targets = _ui.value.selected
        if (targets.isEmpty()) return
        viewModelScope.launch {
            val notice = runCatchingCancellable {
                when (action) {
                    BatchAction.MARK_READ -> feed.setRead(targets, read = true)
                    BatchAction.MARK_UNREAD -> feed.setRead(targets, read = false)
                    BatchAction.FAVORITE -> feed.setFavorite(targets, favorite = true)
                    BatchAction.UNFAVORITE -> feed.setFavorite(targets, favorite = false)
                    BatchAction.DELETE -> feed.delete(targets)
                }
            }.getOrElse { LibraryNotice.BatchFailed }
            _ui.update { state ->
                when (notice) {
                    is LibraryNotice.BatchApplied -> state.clearSelection().copy(message = notice)
                    is LibraryNotice.BatchUnsupported -> state.copy(message = notice)
                    LibraryNotice.BatchFailed, LibraryNotice.LoadFailed -> state.copy(message = notice)
                }
            }
            // The visible rows were answered from the table as it stood before the write, so
            // during a search they keep showing "On page N of M" until the next keystroke. Re-run
            // the query — immediately, because the user started this and is watching for it.
            val query = _ui.value.query
            if (notice is LibraryNotice.BatchApplied && query.isNotBlank()) {
                search(query, debounce = false)
            }
        }
    }

    /**
     * Runs [query] against the feed, cancelling whatever was in flight.
     *
     * @param debounce true waits for a pause in typing; false runs now, for a caller re-reading
     *   after an action the user took. A blank query is not a search for nothing — it is the whole
     *   library, which is already in hand.
     */
    private fun search(query: String, debounce: Boolean) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            if (query.isBlank()) {
                _ui.update { it.copy(allBooks = everything, loading = false).recomputed() }
                return@launch
            }
            if (debounce) delay(SEARCH_DEBOUNCE_MS)
            runCatchingCancellable { feed.search(query) }.fold(
                onSuccess = { books ->
                    _ui.update { it.copy(allBooks = books, loading = false, error = null).recomputed() }
                },
                onFailure = {
                    _ui.update { it.copy(loading = false, error = LibraryNotice.LoadFailed) }
                },
            )
        }
    }

    private companion object {
        /**
         * Long enough that a fast typist triggers one search, short enough to feel immediate.
         * The work itself is a scan measured in single-digit milliseconds; this exists to stop a
         * query per keystroke, not because the query is slow.
         */
        const val SEARCH_DEBOUNCE_MS = 200L
    }
}
