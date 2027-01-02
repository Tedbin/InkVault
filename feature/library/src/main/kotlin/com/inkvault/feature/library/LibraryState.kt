package com.inkvault.feature.library

import com.inkvault.core.data.RemoteUnreadSyncState
import com.inkvault.core.scan.SortKey
import com.inkvault.source.NaturalOrder

/**
 * Why the screen has nothing to show.
 *
 * Modelled rather than inferred at the call site, because "no locations configured" and "this
 * shelf happens to be empty" need completely different words, and a fresh install hits the first
 * one — §5.1 says it has to tell the user what to do next rather than showing a blank page.
 */
/** Reading-progress filter chip for library browsing (#41). */
internal enum class ReadStatusFilter { ALL, UNREAD, READING, FINISHED }

/** Scalable organization perspective for the Home shelf below Continue Reading & Favorites. */
internal enum class ShelfGroupMode { COLLECTIONS, UNREAD, ALL }

/** Item-type filter chips inside unified Favorites (#51). */
internal enum class FavoriteTypeFilter { ALL, BOOKS, REMOTE_FOLDERS }

internal enum class LibraryEmptyReason {
    NONE,

    /** No local folder or remote server has been added and no book has been opened yet. */
    NO_LOCATIONS,

    /** Folders are saved and a scan is running, so "nothing yet" would be premature. */
    SCANNING,

    /** Folders are saved and the last scan could not read one of them. */
    SCAN_FAILED,

    /** Folders or servers are saved, the scan finished, and it found no books. */
    LIBRARY_EMPTY,
    NO_SEARCH_MATCHES,
    SECTION_EMPTY,
}

/**
 * Everything the library screens render from.
 *
 * Plain Kotlin on purpose: no Compose, no Android, no Room. The interesting logic here is
 * filtering, ordering and selection, and keeping it free of the Android toolchain means it can be
 * unit-tested directly instead of through a UI test on a device.
 *
 * [allBooks] is already filtered by [query] — the search runs in the repository, not here (see
 * [LibraryFeed.search]).
 */
internal data class LibraryUiState(
    val loading: Boolean,
    val allBooks: List<LibraryBookUi>,
    val query: String,
    val sort: SortSpec,
    val layout: BrowseLayout,
    val grid: GridSpec,
    val section: HomeSection,
    val selected: Set<String>,
    /** False until a folder has been added, judged from the saved locations and not from the books. */
    val hasLocations: Boolean,
    val capabilities: LibraryCapabilities,
    val error: LibraryNotice?,
    /** One-shot feedback from a batch action; cleared once shown. */
    val message: LibraryNotice?,
    /**
     * The current section, in the current order.
     *
     * A field rebuilt only by [recomputed], not a computed property. `by lazy` reads as equivalent
     * and is not: every `copy()` makes a new instance, so ticking one checkbox — or typing one
     * letter — re-filtered and re-sorted the whole library on the main thread. On 5,000 books that
     * is a full sort per long-press.
     */
    val visibleBooks: List<LibraryBookUi>,
    /** A folder scan is running. */
    val scanning: Boolean = false,
    /** The last scan of a saved folder could not read it (or something inside it). */
    val scanFailed: Boolean = false,
    /** Active source filter chip (`All`, `Local`, mounted `Nas`, or `OfflineReady`). */
    val sourceFilter: LibrarySourceFilter = LibrarySourceFilter.All,
    /** Mounted SMB server filters discovered from the active section's books, rebuilt by [recomputed]. */
    val nasFilters: List<LibrarySourceFilter.Nas> = emptyList(),
    /** Books belonging to the active section before applying [sourceFilter], used for accurate chip counts. */
    val sectionBooks: List<LibraryBookUi> = emptyList(),
    /** True when at least one remote SMB/NAS server is configured (#19). */
    val hasRemoteServers: Boolean = false,
    /** Active read-status filter (#41). */
    val readStatusFilter: ReadStatusFilter = ReadStatusFilter.ALL,
    /** User preference for showing the Continue Reading strip above Comics (#41). */
    val showContinueReading: Boolean = true,
    /** User preference for showing the Pinned SMB Folders strip above Comics (#50). */
    val showPinnedFolders: Boolean = true,
    /** Pinned SMB directory shortcuts surfaced on Home (#50). */
    val pinnedFolders: List<PinnedFolderUi> = emptyList(),
    /** Favorited SMB directories surfaced in unified Favorites (#51). */
    val favoriteFolders: List<FavoriteFolderUi> = emptyList(),
    /** Active type filter chip in unified Favorites (#51). */
    val favoriteTypeFilter: FavoriteTypeFilter = FavoriteTypeFilter.ALL,
    /** Scalable organization perspective for the Home shelf (Collections / Unread / All). */
    val shelfGroupMode: ShelfGroupMode = ShelfGroupMode.COLLECTIONS,
    /** Newly added files detected inside watched remote folders (excluding already-read books). */
    val remoteArrivals: List<RemoteArrivalUi> = emptyList(),
    /** Live sync state of recursive watched-folder checking. */
    val unreadSync: RemoteUnreadSyncState = RemoteUnreadSyncState(),
    /** Optional watched-folder filter (`serverId:folderPath`) for the Home New Arrivals feed. */
    val selectedArrivalFolderKey: String? = null,
) {

    val selectionActive: Boolean get() = selected.isNotEmpty()

    val selectedCount: Int get() = selected.size

    /** True when Favorites has neither favorited books nor favorited SMB directories (#51). */
    val isFavoritesEmpty: Boolean
        get() = section == HomeSection.FAVORITES && query.isBlank() &&
            sectionBooks.isEmpty() && favoriteFolders.isEmpty()

    /** Show search/sort/layout controls except while selecting or when Favorites is empty (#51). */
    val showLibraryControls: Boolean
        get() = !selectionActive && !isFavoritesEmpty

    /** Show lightweight All / Books / Remote folders filter chips only when both item types exist (#51). */
    val showFavoriteTypeFilterRow: Boolean
        get() = section == HomeSection.FAVORITES && query.isBlank() && !selectionActive &&
            sectionBooks.isNotEmpty() && favoriteFolders.isNotEmpty()

    /**
     * Whether the source filter chip bar should be displayed.
     *
     * Always hidden while loading, errored, or selecting. Always shown when a non-All filter is
     * active so the user can return to All. Otherwise shown only when the active tab actually has
     * books from at least two distinct sources — avoiding contradictory counts on empty tabs or
     * wasted header space on single-source shelves.
     */
    val showSourceFilterRow: Boolean
        get() {
            if (loading || error != null || selectionActive) return false
            if (sourceFilter != LibrarySourceFilter.All) return true
            if (sectionBooks.isEmpty()) return false
            var distinctSources = 0
            if (sectionBooks.any { it.matchesSource(LibrarySourceFilter.Local) }) distinctSources++
            distinctSources += nasFilters.size
            if (sectionBooks.any { it.matchesSource(LibrarySourceFilter.OfflineReady) }) distinctSources++
            return distinctSources > 1
        }

    val emptyReason: LibraryEmptyReason
        get() = when {
            // A read failure is its own message; saying "no folders yet" over it would be a lie.
            loading || error != null -> LibraryEmptyReason.NONE
            visibleBooks.isNotEmpty() -> LibraryEmptyReason.NONE
            section == HomeSection.FAVORITES && query.isBlank() && favoriteFolders.isNotEmpty() ->
                LibraryEmptyReason.NONE
            // SMB-only users or users who opened a single/remote book have books or servers even
            // with zero local folders configured (#19).
            !(hasLocations || hasRemoteServers || allBooks.isNotEmpty()) -> LibraryEmptyReason.NO_LOCATIONS
            query.isNotBlank() -> LibraryEmptyReason.NO_SEARCH_MATCHES
            allBooks.isNotEmpty() -> LibraryEmptyReason.SECTION_EMPTY
            // Nothing in the library at all, and only now does it matter why.
            scanning -> LibraryEmptyReason.SCANNING
            scanFailed -> LibraryEmptyReason.SCAN_FAILED
            else -> LibraryEmptyReason.LIBRARY_EMPTY
        }

    companion object {
        /** Opening state: loading, nothing known yet, not yet proven to have no locations. */
        val Initial = LibraryUiState(
            loading = true,
            allBooks = emptyList(),
            query = "",
            sort = SortSpec(SortKey.NAME, ascending = true),
            layout = BrowseLayout.GRID,
            grid = GridSpec.Default,
            section = HomeSection.COMICS,
            selected = emptySet(),
            hasLocations = true,
            capabilities = LibraryCapabilities.None,
            error = null,
            message = null,
            visibleBooks = emptyList(),
        )
    }
}

/**
 * Rebuilds everything derived from [LibraryUiState.allBooks], [LibraryUiState.section] and
 * [LibraryUiState.sort].
 *
 * The only thing that rebuilds them, and the only three things that have to call it: a selection
 * toggle, a layout change or a grid-column change must not pay for a re-sort of the library.
 */
internal fun LibraryUiState.recomputed(): LibraryUiState {
    // A search looks through the whole library; otherwise scope to the active section first so
    // source filter chip counts always match the active tab.
    val inSectionAllSources = if (query.isNotBlank()) allBooks else allBooks.inSection(section)
    val nasFilters = inSectionAllSources.availableNasFilters()
    val inSection = inSectionAllSources
        .filterBySource(sourceFilter)
        .filterByReadStatus(readStatusFilter)
    // Recent is a history, so it runs newest first whatever the sort chips say.
    val visible = if (section == HomeSection.RECENT) {
        inSection.sortedByDescending { it.lastReadAt ?: 0L }
    } else {
        inSection.sortedBy(sort)
    }
    return copy(visibleBooks = visible, nasFilters = nasFilters, sectionBooks = inSectionAllSources)
}

/**
 * Orders books the way `LibraryIndex.sort` orders a scan.
 */
internal fun List<LibraryBookUi>.sortedBy(spec: SortSpec): List<LibraryBookUi> {
    val ordered = when (spec.key) {
        SortKey.NAME -> sortedWith(
            compareBy<LibraryBookUi, String>(NaturalOrder) { it.displayName }
                .thenBy(NaturalOrder) { it.originalFilename },
        )
        SortKey.SIZE -> sortedBy { it.sizeBytes }
        SortKey.DATE -> sortedBy { it.date }
        SortKey.LAST_READ -> sortedBy { it.lastReadAt ?: 0L }
        SortKey.PROGRESS -> sortedBy { it.progressFraction ?: -1f }
        SortKey.PAGE_COUNT -> sortedBy { it.pageCount ?: 0 }
    }
    return if (spec.ascending) ordered else ordered.reversed()
}

/**
 * Picks a sort field, flipping direction when the field is already active.
 */
internal fun SortSpec.select(key: SortKey): SortSpec =
    if (this.key == key) copy(ascending = !ascending) else SortSpec(key, ascending = true)

/** The subset a home section shows: comics and books split by format, recent is anything opened. */
internal fun List<LibraryBookUi>.inSection(section: HomeSection): List<LibraryBookUi> =
    when (section) {
        // Unified library (#54): PDFs and archives live together in the main Comics shelf.
        HomeSection.COMICS -> this
        HomeSection.RECENT -> filter { it.readState != ReadState.UNREAD }
        HomeSection.FAVORITES -> filter { it.isFavorite }
    }

internal fun LibraryUiState.toggleSelection(path: String): LibraryUiState =
    copy(selected = if (path in selected) selected - path else selected + path)

internal fun LibraryUiState.clearSelection(): LibraryUiState =
    if (selected.isEmpty()) this else copy(selected = emptySet())

/**
 * Selects everything currently on screen — not everything in the library. Selecting rows the user
 * cannot see and then offering to delete them is how people lose files.
 */
internal fun LibraryUiState.selectAllVisible(): LibraryUiState =
    copy(selected = visibleBooks.mapTo(LinkedHashSet(visibleBooks.size)) { it.path })

/** Filters books by their [ReadState] according to [filter] (#41). */
internal fun List<LibraryBookUi>.filterByReadStatus(filter: ReadStatusFilter): List<LibraryBookUi> =
    when (filter) {
        ReadStatusFilter.ALL -> this
        ReadStatusFilter.UNREAD -> filter { it.readState == ReadState.UNREAD }
        ReadStatusFilter.READING -> filter { it.readState == ReadState.IN_PROGRESS }
        ReadStatusFilter.FINISHED -> filter { it.readState == ReadState.FINISHED }
    }
