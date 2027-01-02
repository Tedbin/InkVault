package com.inkvault.feature.remote

import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.inkvault.core.data.OfflineCopyDao
import com.inkvault.core.data.OfflineCopyEntity
import com.inkvault.core.data.RemoteDirSnapshotDao
import com.inkvault.core.data.RemoteDirSnapshotEntity
import com.inkvault.core.data.RemoteFolderBookmarksStore
import com.inkvault.core.data.StorageLocationDao
import org.json.JSONArray
import org.json.JSONObject
import com.inkvault.core.data.StorageLocationEntity
import com.inkvault.core.data.runCatchingCancellable
import com.inkvault.core.thumbnails.ThumbRequest
import com.inkvault.core.thumbnails.ThumbnailPipeline
import com.inkvault.model.RemotePerfConfig
import com.inkvault.model.RemotePerfRuntime
import com.inkvault.remote.core.TransportCoverFetcher
import com.inkvault.remote.core.RemoteReadingQueue
import com.inkvault.remote.core.encodeRemoteUri
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.WeakHashMap
import javax.inject.Inject

/** Folder browser states: loading, content, or a listing failure with its path for retry. */
sealed interface BrowseState {
    data object Loading : BrowseState
    data class Content(
        val path: String,
        val rootPath: String,
        val entries: List<RemoteEntry>,
        val sortOrder: BrowseSortOrder = BrowseSortOrder.NAME,
        val sortAscending: Boolean = true,
        val imageEntryCount: Int = countScatterImages(entries),
        val hasScatterImages: Boolean = imageEntryCount > 0,
        val serverTitle: String = "",
    ) : BrowseState
    data class Failed(val path: String, val serverTitle: String = "") : BrowseState
}

/** True when [BrowseState] sits below the server's root so Back steps up instead of popping the screen (#26). */
fun BrowseState.canGoUp(): Boolean = when (this) {
    is BrowseState.Content -> path.trimEnd('/') != rootPath.trimEnd('/') && path != ROOT_PATH
    is BrowseState.Failed -> path != ROOT_PATH
    BrowseState.Loading -> false
}

/** Cover per book path: absent means still loading, so the grid never waits for covers. */
sealed interface CoverState {
    data class Ready(val bitmap: Bitmap) : CoverState
    data object Failed : CoverState
}

/**
 * Folder browser for one file server (SMB/FTP). The path lives in the [SavedStateHandle]
 * under the nav-arg key, always in [Uri.encode]d form so a restore decodes exactly once —
 * the same value the browse route carries, so process death and fresh navigation agree.
 * The last opened folder is also remembered per server in [BrowseHistoryStore] for the
 * next launch; the handle wins when both exist.
 *
 * Listing runs on IO and is cancellable: a new navigation cancels the in-flight list and
 * its cover pass. A vanishing server is the normal case (NAS asleep, Wi-Fi roam) and
 * reads as [BrowseState.Failed] with a retry, never a crash.
 */
@HiltViewModel
class BrowseViewModel private constructor(
    private val savedStateHandle: SavedStateHandle,
    private val browser: RemoteBrowser,
    private val covers: TransportCoverFetcher,
    private val history: BrowseHistoryStore,
    private val thumbnails: ThumbnailPipeline,
    private val storageLocations: StorageLocationDao?,
    private val offlineCopies: OfflineCopyDao?,
    private val folderBookmarks: RemoteFolderBookmarksStore?,
    private val dirSnapshots: RemoteDirSnapshotDao?,
    private val snapshotCache: BrowseSnapshotCache?,
    @Suppress("UNUSED_PARAMETER") unusedMarker: Unit,
) : ViewModel() {

    @Inject constructor(
        savedStateHandle: SavedStateHandle,
        browser: RemoteBrowser,
        covers: TransportCoverFetcher,
        history: BrowseHistoryStore,
        thumbnails: ThumbnailPipeline,
        storageLocations: StorageLocationDao,
        offlineCopies: OfflineCopyDao,
        folderBookmarks: RemoteFolderBookmarksStore,
        dirSnapshots: RemoteDirSnapshotDao,
        snapshotCache: BrowseSnapshotCache,
    ) : this(
        savedStateHandle, browser, covers, history, thumbnails,
        storageLocations, offlineCopies, folderBookmarks, dirSnapshots, snapshotCache, Unit,
    )

    internal constructor(
        savedStateHandle: SavedStateHandle,
        browser: RemoteBrowser,
        covers: TransportCoverFetcher,
        history: BrowseHistoryStore,
        thumbnails: ThumbnailPipeline,
        folderBookmarks: RemoteFolderBookmarksStore? = null,
        snapshotCache: BrowseSnapshotCache? = null,
    ) : this(
        savedStateHandle, browser, covers, history, thumbnails,
        null, null, folderBookmarks, null, snapshotCache, Unit,
    )

    val serverId: String = requireNotNull(savedStateHandle[KEY_SERVER_ID]) {
        "browse needs a server id"
    }

    /** Initial path argument (e.g. when opened from a Favorite folder), used to avoid title flash. */
    val initialPath: String? = savedStateHandle.get<String>(KEY_PATH)?.let(Uri::decode)

    /** Cached server title known at Frame 0 so even uncached first visits never flash a generic title. */
    val initialServerTitle: String = snapshotCache?.serverTitle(serverId).orEmpty()

    private val initialCachedPath: String? =
        initialPath ?: snapshotCache?.lastPath(serverId) ?: lastSessionPath(browser, serverId)

    private val initialSnapshot: BrowseDirSnapshot? = initialCachedPath?.let { path ->
        snapshotCache?.get(serverId, path)
            ?: cachedSessionSnapshot(browser, serverId, path)?.let {
                BrowseDirSnapshot(it.rootPath, it.serverTitle, it.entries)
            }
    }

    private val _state = MutableStateFlow<BrowseState>(
        if (initialCachedPath != null && initialSnapshot != null) {
            BrowseState.Content(
                path = initialCachedPath,
                rootPath = initialSnapshot.rootPath,
                entries = initialSnapshot.entries,
                serverTitle = initialSnapshot.serverTitle,
            )
        } else {
            BrowseState.Loading
        },
    )
    val state: StateFlow<BrowseState> = _state

    private val _covers = MutableStateFlow<Map<String, CoverState>>(emptyMap())
    val coversByPath: StateFlow<Map<String, CoverState>> = _covers

    val pinnedDirs: StateFlow<Set<String>> by lazy {
        (folderBookmarks?.observePinnedForServer(serverId) ?: history.observePinnedDirs(serverId))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    }

    val favoriteDirs: StateFlow<Set<String>> by lazy {
        (folderBookmarks?.observeFavoritesForServer(serverId) ?: MutableStateFlow(emptySet()))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    }

    private val _folderItemCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val folderItemCounts: StateFlow<Map<String, Int>> = _folderItemCounts

    val mountedDirs: StateFlow<Set<String>> by lazy {
        history.observeMountedDirs(serverId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    }

    val offlineStates: StateFlow<Map<String, String>> by lazy {
        (
            offlineCopies?.observeAll()?.map { list ->
                list.filter { it.serverId == serverId }.associate { it.bookPath to it.state }
            } ?: MutableStateFlow(emptyMap())
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())
    }

    /** Queues or marks a remote book entry for offline local caching (#43). */
    fun queueOfflineDownload(entry: RemoteEntry) {
        if (entry.isDirectory) return
        val dao = offlineCopies ?: return
        val bookPath = encodeRemoteUri(serverId, entry.path)
        viewModelScope.launch(Dispatchers.IO) {
            dao.upsert(
                OfflineCopyEntity(
                    bookPath = bookPath,
                    serverId = serverId,
                    localPath = "",
                    expectedSizeBytes = entry.sizeBytes,
                    downloadedBytes = 0L,
                    remoteMtimeMs = entry.lastModifiedMs,
                    state = "DOWNLOADING",
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    private var listJob: Job? = null
    private var coverJob: Job? = null
    @Volatile private var visibleBookPaths: List<String> = emptyList()
    private var rootCache: String? = null
    private var resolvedServerTitle: String = ""
    private val dirCache = LinkedHashMap<String, List<RemoteEntry>>(MAX_DIR_CACHE, 0.75f, true)
    private var currentSortOrder: BrowseSortOrder = BrowseSortOrder.NAME
    private var currentSortAscending: Boolean = true

    init {
        if (initialCachedPath != null && initialSnapshot != null) {
            rootCache = initialSnapshot.rootPath
            resolvedServerTitle = initialSnapshot.serverTitle
            dirCache[initialCachedPath] = initialSnapshot.entries
            startCovers(initialSnapshot.entries)
        } else if (initialServerTitle.isNotEmpty()) {
            resolvedServerTitle = initialServerTitle
        }
        viewModelScope.launch {
            start(restored = initialPath)
        }
    }

    /** Opens a subfolder: remembers it for restore and history, then lists it. */
    fun openDir(path: String) {
        savedStateHandle[KEY_PATH] = Uri.encode(path)
        load(path, persist = true)
    }

    /** Row tap: folders descend, books open in the reader through [readerUriFor]. */
    fun onEntryTap(
        entry: RemoteEntry,
        onOpenBook: (String) -> Unit,
        orderedBooks: List<RemoteEntry>? = null,
    ) {
        if (entry.isDirectory) {
            openDir(entry.path)
        } else {
            // Issue #46: persist the active subfolder before launching the reader so returning
            // (including after process death) restores the exact folder rather than root.
            currentPath()?.let { activePath ->
                savedStateHandle[KEY_PATH] = Uri.encode(activePath)
                viewModelScope.launch {
                    runCatchingCancellable { history.saveDir(serverId, activePath) }
                }
            }
            val siblings = orderedBooks ?: (state.value as? BrowseState.Content)
                ?.entries
                ?.filter { !it.isDirectory }
                .orEmpty()
            if (siblings.isNotEmpty()) {
                RemoteReadingQueue.set(siblings.map(::readerUriFor))
            }
            onOpenBook(readerUriFor(entry))
        }
    }

    /** Re-sorts the current folder entries in place by [order] and direction. */
    fun setSortOrder(order: BrowseSortOrder, ascending: Boolean = true) {
        currentSortOrder = order
        currentSortAscending = ascending
        val current = _state.value
        if (current is BrowseState.Content) {
            _state.value = current.copy(
                entries = current.entries.sortedByOrder(order, ascending),
                sortOrder = order,
                sortAscending = ascending,
            )
        }
    }

    /** Re-lists the current folder in-place (for pull-to-refresh). */
    fun refreshCurrent() {
        val current = currentPath()
        if (current != null) {
            load(current, persist = false, useCache = false)
        } else {
            retry()
        }
    }

    /**
     * Steps one folder up. False at the record root (or while loading), where the host
     * pops the screen instead — the browser never climbs above the server's root.
     */
    fun goUp(): Boolean {
        val current = currentPath() ?: return false
        val parent = parentOf(current) ?: return false
        if (current == rootCache) return false
        openDir(parent)
        return true
    }

    /** Re-lists the current folder after a failure, re-resolving a root that may have healed. */
    /** Pins or unpins the currently open remote directory as a quick-jump shortcut (#36). */
    fun togglePinCurrent() {
        val path = currentPath() ?: return
        togglePinDir(path)
    }

    /** Pins or unpins any remote directory as a Home-screen shortcut (#50). */
    fun togglePinDir(path: String) {
        viewModelScope.launch {
            if (folderBookmarks != null) {
                folderBookmarks.togglePinned(serverId, path)
            } else {
                history.togglePinnedDir(serverId, path)
            }
        }
    }

    /** Stars or unstars the currently open remote directory in unified Favorites (#51). */
    fun toggleFavoriteCurrent() {
        val path = currentPath() ?: return
        toggleFavoriteDir(path)
    }

    /** Stars or unstars any remote directory in unified Favorites (#51). */
    fun toggleFavoriteDir(path: String, displayName: String = "") {
        val store = folderBookmarks ?: return
        viewModelScope.launch { store.toggleFavorite(serverId, path, displayName) }
    }

    /** Mounts or unmounts the currently open remote directory as a library scan source (#36). */
    fun toggleMountCurrent() {
        val path = currentPath() ?: return
        toggleMountDir(path)
    }

    /** Mounts or unmounts any remote directory as a library scan source (#50, #52). */
    fun toggleMountDir(path: String) {
        viewModelScope.launch {
            val mounted = history.toggleMountedDir(serverId, path)
            val locationId = "remote:$serverId:$path"
            val dao = storageLocations ?: return@launch
            runCatchingCancellable {
                if (mounted) {
                    val fallback = resolvedServerTitle.ifBlank { serverId }
                    val label = path.trimEnd('/').substringAfterLast('/').ifBlank { fallback }
                    dao.upsert(
                        StorageLocationEntity(
                            id = locationId,
                            sourceType = "SMB_MOUNT",
                            uriOrPath = encodeRemoteUri(serverId, path),
                            serverId = serverId,
                            remotePath = path,
                            label = label,
                            enabled = true,
                            createdAt = System.currentTimeMillis(),
                        ),
                    )
                } else {
                    dao.deleteById(locationId)
                }
            }
        }
    }

    fun retry() {
        viewModelScope.launch { start() }
    }

    /**
     * Reader Uri for a book row: the only minting point, so hostile names (`+`, `%2F`,
     * non-ASCII) round-trip through [com.inkvault.remote.core.parseRemoteUri] exactly.
     */
    fun readerUriFor(entry: RemoteEntry): String =
        encodeRemoteUri(serverId, entry.path)

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun load(path: String, persist: Boolean = false, useCache: Boolean = true) {
        listJob?.cancel()
        val cachedEntries = if (useCache) dirCache[path] else null
        val cachedRoot = rootCache
        val currentContent = _state.value as? BrowseState.Content
        val hasVisibleContent = currentContent != null
        val alreadyShowingCached = cachedEntries != null &&
            currentContent != null &&
            currentContent.path == path &&
            currentContent.entries == cachedEntries
        if (!alreadyShowingCached) {
            coverJob?.cancel()
        }
        if (cachedEntries != null && cachedRoot != null && !alreadyShowingCached) {
            publishContent(path, cachedRoot, cachedEntries)
        } else if (!hasVisibleContent) {
            _covers.value = emptyMap()
            _state.value = BrowseState.Loading
        }
        listJob = viewModelScope.launch {
            val loadingFallback = scheduleLoadingFallback(cachedEntries == null && hasVisibleContent)
            if (persist) {
                try {
                    history.saveDir(serverId, path)
                } catch (e: IOException) {
                    Log.w(TAG, "history save failed for $serverId", e)
                }
            }
            try {
                val root = rootCache ?: withContext(Dispatchers.IO) {
                    browser.rootPath(serverId)
                }.also { rootCache = it }
                if (resolvedServerTitle.isEmpty()) {
                    resolvedServerTitle = runCatching {
                        withContext(Dispatchers.IO) { browser.serverTitle(serverId) }
                    }.getOrDefault("")
                }
                // Cold-start stale-while-revalidate: hydrate from snapshotCache or Room if init
                // missed (e.g. first visit to a deep path or process restore before warmUp finished).
                var hydratedFromDisk = cachedEntries != null
                if (!hydratedFromDisk && useCache) {
                    val diskEntries = withContext(Dispatchers.IO) {
                        snapshotCache?.warmUp()
                        snapshotCache?.get(serverId, path)?.entries
                            ?: dirSnapshots?.let { dao ->
                                runCatchingCancellable { dao.get(serverId, path) }
                                    .getOrNull()
                                    ?.let { decodePersistedEntries(it.entriesJson) }
                            }
                    }
                    if (diskEntries != null) {
                        loadingFallback?.cancel()
                        hydratedFromDisk = true
                        dirCache[path] = diskEntries
                        publishContent(path, root, diskEntries)
                    }
                }
                val entries = withContext(Dispatchers.IO) {
                    browser.listDir(serverId, path)
                }
                loadingFallback?.cancel()
                val unchanged = hydratedFromDisk && dirCache[path] == entries
                cacheDir(path, entries, persist)
                if (!unchanged || _state.value !is BrowseState.Content) {
                    publishContent(path, root, entries)
                }
            } catch (e: CancellationException) {
                loadingFallback?.cancel()
                throw e
            } catch (e: IOException) {
                loadingFallback?.cancel()
                Log.w(TAG, "listDir failed for server=$serverId path=$path cached=${cachedEntries != null}", e)
                // If a cached snapshot is already on screen for this path, keep it visible rather
                // than replacing it with a full-screen error on a transient refresh hiccup (#26).
                val showingThisPath = (_state.value as? BrowseState.Content)?.path == path
                if (cachedEntries == null && !showingThisPath) {
                    _covers.value = emptyMap()
                    _state.value = BrowseState.Failed(path, resolvedServerTitle)
                }
            }
        }
    }


    private fun CoroutineScope.scheduleLoadingFallback(enabled: Boolean): Job? {
        if (!enabled) return null
        return launch {
            delay(LOADING_GRACE_MS)
            _covers.value = emptyMap()
            _state.value = BrowseState.Loading
        }
    }

    private fun publishContent(path: String, rootPath: String, entries: List<RemoteEntry>) {
        val previousPath = (_state.value as? BrowseState.Content)?.path
        if (previousPath != path) {
            _covers.value = emptyMap()
        }
        val ordered = if (currentSortOrder == BrowseSortOrder.NAME && currentSortAscending) {
            entries
        } else {
            entries.sortedByOrder(currentSortOrder, currentSortAscending)
        }
        _state.value = BrowseState.Content(
            path = path,
            rootPath = rootPath,
            entries = ordered,
            sortOrder = currentSortOrder,
            sortAscending = currentSortAscending,
            serverTitle = resolvedServerTitle,
        )
        startCovers(ordered)
    }

    private fun cacheDir(path: String, entries: List<RemoteEntry>, persist: Boolean = false) {
        dirCache[path] = entries
        _folderItemCounts.update { it + (path to entries.size) }
        if (dirCache.size > MAX_DIR_CACHE) {
            val eldest = dirCache.entries.iterator().next().key
            dirCache.remove(eldest)
        }
        rootCache?.let { root ->
            val recordLast = persist || initialPath == null
            putSessionSnapshot(
                browser = browser,
                serverId = serverId,
                path = path,
                snapshot = SessionDirSnapshot(root, resolvedServerTitle, entries),
                recordAsLastPath = recordLast,
            )
            snapshotCache?.put(
                serverId = serverId,
                path = path,
                snapshot = BrowseDirSnapshot(root, resolvedServerTitle, entries),
                recordAsLastPath = recordLast,
            )
        }
        dirSnapshots?.let { dao ->
            val now = System.currentTimeMillis()
            val encoded = encodePersistedEntries(entries)
            viewModelScope.launch(Dispatchers.IO) {
                runCatchingCancellable {
                    dao.upsert(
                        RemoteDirSnapshotEntity(
                            serverId = serverId,
                            path = path,
                            lastModifiedMs = entries.maxOfOrNull { it.lastModifiedMs } ?: 0L,
                            entryCount = entries.size,
                            entriesJson = encoded,
                            syncedAtMs = now,
                        ),
                    )
                }
            }
        }
    }

    /** Reports currently visible book paths from the grid/list viewport so covers fetch on-screen items first. */
    fun onVisibleBooksChanged(paths: List<String>) {
        visibleBookPaths = paths
    }

    /**
     * Two-stage viewport-first cover pass:
     * 1. Instantly hydrate every cover already cached in memory or disk (zero network throttling).
     * 2. Fetch remaining uncached covers with bounded concurrency from [RemotePerfRuntime],
     *    always picking visible viewport books first before offscreen entries.
     */
    private fun startCovers(entries: List<RemoteEntry>) {
        coverJob?.cancel()
        val books = entries.filter { !it.isDirectory }.take(MAX_COVERS_PER_FOLDER)
        if (books.isEmpty()) return
        coverJob = viewModelScope.launch {
            val requestByPath = books.associate { entry ->
                entry.path to ThumbRequest.of(
                    sourceId = readerUriFor(entry),
                    pageIndex = 0,
                    width = ThumbRequest.BUCKET_SMALL,
                )
            }
            val cachedHits = hydrateCachedCovers(books, requestByPath)
            if (cachedHits.isNotEmpty()) {
                _covers.update { current -> current + cachedHits }
            }
            val uncached = books.filter { it.path !in cachedHits }
            if (uncached.isNotEmpty()) {
                fetchUncachedCovers(this, uncached, requestByPath)
            }
        }
    }

    private suspend fun hydrateCachedCovers(
        books: List<RemoteEntry>,
        requestByPath: Map<String, ThumbRequest>,
    ): Map<String, CoverState> = withContext(Dispatchers.IO) {
        val hits = LinkedHashMap<String, CoverState>()
        for (entry in books) {
            ensureActive()
            val req = requestByPath.getValue(entry.path)
            val bmp = runCatchingCancellable {
                thumbnails.cached(req, Bitmap.Config.ARGB_8888)
            }.getOrNull()
            if (bmp != null) hits[entry.path] = CoverState.Ready(bmp)
        }
        hits
    }

    private suspend fun fetchUncachedCovers(
        scope: CoroutineScope,
        uncached: List<RemoteEntry>,
        requestByPath: Map<String, ThumbRequest>,
    ) {
        val pending = LinkedHashMap<String, RemoteEntry>(uncached.size)
        for (entry in uncached) pending[entry.path] = entry
        val pendingLock = Any()
        val workerCount = RemotePerfRuntime.current.coverConcurrency
            .coerceIn(RemotePerfConfig.MIN_COVER_CONCURRENCY, RemotePerfConfig.MAX_COVER_CONCURRENCY)
        (0 until workerCount).map {
            scope.async(Dispatchers.IO) {
                while (true) {
                    ensureActive()
                    val entry = takeNextPendingCover(pending, pendingLock) ?: break
                    val fetched = runCatchingCancellable {
                        thumbnails.load(requestByPath.getValue(entry.path), Bitmap.Config.ARGB_8888) {
                            covers.coverBytes(serverId, entry.path)
                        }
                    }.getOrNull()
                    ensureActive()
                    val cover = if (fetched != null) CoverState.Ready(fetched) else CoverState.Failed
                    _covers.update { current -> current + (entry.path to cover) }
                }
            }
        }.joinAll()
    }

    private fun takeNextPendingCover(
        pending: LinkedHashMap<String, RemoteEntry>,
        lock: Any,
    ): RemoteEntry? = synchronized(lock) {
        if (pending.isEmpty()) return null
        for (visPath in visibleBookPaths) {
            pending.remove(visPath)?.let { return it }
        }
        val firstKey = pending.keys.firstOrNull() ?: return null
        pending.remove(firstKey)
    }

    /**
     * Resolves where browsing starts, then loads it. Three honest states for the
     * root: known (clamp the restored/remembered path into it), known-"/" (everything
     * absolute is inside), and unknown — a failed probe loads NOTHING, because a path
     * cannot be validated against a root nobody has. The failure surfaces with retry
     * instead, which re-resolves from scratch.
     */
    private suspend fun start(restored: String? = null) {
        val root = rootOrNull() ?: run {
            _state.value = BrowseState.Failed(restored ?: ROOT_PATH)
            return
        }
        rootCache = root
        val remembered = if (restored == null) history.lastDir(serverId) else null
        // Either start path can lie outside the record root: the handle survives
        // a root narrowing (process death between edit and browse), and so can
        // the remembered folder. Clamp both into the root; the root itself stays.
        load(listOfNotNull(restored, remembered).firstOrNull { isWithinRoot(it, root) } ?: root)
    }

    private suspend fun rootOrNull(): String? =
        runCatchingCancellable {
            withContext(Dispatchers.IO) { browser.rootPath(serverId) }
        }.onFailure { e ->
            Log.w(TAG, "rootPath failed for server=$serverId", e)
        }.getOrNull()

    /**
     * True when [path] is the root or lives under it. The root itself is absolute;
     * anything else must carry the root plus its separator, so a sibling prefix
     * ("/books2" under root "/books") never passes.
     */
    private fun isWithinRoot(path: String, root: String): Boolean {
        if (root == ROOT_PATH) return path.startsWith(ROOT_PATH)
        val base = root.trimEnd('/')
        return path == base || path.startsWith("$base/")
    }

    private fun currentPath(): String? = when (val current = _state.value) {
        is BrowseState.Content -> current.path
        is BrowseState.Failed -> current.path
        BrowseState.Loading -> savedStateHandle.get<String>(KEY_PATH)?.let(Uri::decode)
    }

    private companion object {
        const val KEY_SERVER_ID = "serverId"
        const val KEY_PATH = "path"
        const val TAG = "Browse"

        /** Cover pass ceiling per folder: a huge drop lists first, depicts later. */
        const val MAX_COVERS_PER_FOLDER = 200

        /** Bounded LRU snapshot cache for instant parent/breadcrumb directory transitions (#26). */
        const val MAX_DIR_CACHE = 32

        /** Grace period before showing Loading shimmer on subfolder navigation, avoiding LAN flicker. */
        const val LOADING_GRACE_MS = 250L

        /**
         * In-memory session snapshot cache scoped by [RemoteBrowser] instance so re-opening a
         * Favorite SMB folder avoids Loading flash while keeping isolated test browsers clean.
         */
        private val sessionCache = WeakHashMap<RemoteBrowser, LinkedHashMap<Pair<String, String>, SessionDirSnapshot>>()
        private val sessionLastPaths = WeakHashMap<RemoteBrowser, MutableMap<String, String>>()

        private fun lastSessionPath(browser: RemoteBrowser, serverId: String): String? =
            synchronized(sessionCache) { sessionLastPaths[browser]?.get(serverId) }

        private fun cachedSessionSnapshot(
            browser: RemoteBrowser,
            serverId: String,
            path: String,
        ): SessionDirSnapshot? = synchronized(sessionCache) {
            sessionCache[browser]?.get(serverId to path)
        }

        private fun putSessionSnapshot(
            browser: RemoteBrowser,
            serverId: String,
            path: String,
            snapshot: SessionDirSnapshot,
            recordAsLastPath: Boolean,
        ) = synchronized(sessionCache) {
            val map = sessionCache.getOrPut(browser) {
                LinkedHashMap(MAX_DIR_CACHE, 0.75f, true)
            }
            map[serverId to path] = snapshot
            if (recordAsLastPath) {
                sessionLastPaths.getOrPut(browser) { mutableMapOf() }[serverId] = path
            }
            if (map.size > MAX_DIR_CACHE) {
                val eldestKey = map.entries.iterator().next().key
                map.remove(eldestKey)
            }
        }

        private data class SessionDirSnapshot(
            val rootPath: String,
            val serverTitle: String,
            val entries: List<RemoteEntry>,
        )

        fun parentOf(path: String): String? {
            if (path == ROOT_PATH) return null
            val parent = path.trimEnd('/').substringBeforeLast('/', ROOT_PATH)
            if (parent == path || parent.isEmpty()) return ROOT_PATH
            return parent
        }

        fun encodePersistedEntries(entries: List<RemoteEntry>): String {
            val arr = JSONArray()
            entries.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("n", e.name)
                        .put("p", e.path)
                        .put("d", e.isDirectory)
                        .put("s", e.sizeBytes)
                        .put("m", e.lastModifiedMs),
                )
            }
            return arr.toString()
        }

        fun decodePersistedEntries(raw: String): List<RemoteEntry>? = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(::decodePersistedEntry)?.let(::add)
                }
            }
        }.getOrNull()

        private fun decodePersistedEntry(obj: JSONObject): RemoteEntry? {
            val name = obj.optString("n").takeIf { it.isNotBlank() } ?: return null
            val path = obj.optString("p").takeIf { it.isNotBlank() } ?: return null
            return RemoteEntry(
                name = name,
                path = path,
                isDirectory = obj.optBoolean("d", false),
                sizeBytes = obj.optLong("s", 0L),
                lastModifiedMs = obj.optLong("m", 0L),
            )
        }
    }
}
