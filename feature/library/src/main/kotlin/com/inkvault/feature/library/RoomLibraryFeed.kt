package com.inkvault.feature.library

import com.inkvault.core.data.BookPath
import com.inkvault.core.data.FOLDER_FORMAT
import com.inkvault.core.data.LibraryBook
import com.inkvault.core.data.LibraryReading
import com.inkvault.core.data.LibraryRepository
import com.inkvault.core.data.PageViewDao
import com.inkvault.core.data.ProgressDao
import com.inkvault.core.data.ReadingProgress
import com.inkvault.core.data.RemoteServerDao
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.data.settings.AppPrefsSource
import com.inkvault.core.scan.LibraryChange
import com.inkvault.model.IssueNumber
import com.inkvault.model.ParsedName
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [LibraryFeed] over the shipped repository and the progress table.
 *
 * Progress joins on `LibraryBook.contentKey`, which since 6f7d70d is `BookIdentity.of(name, size)`
 * — the same key `ReadingProgress.bookId` now carries, however the book was opened.
 */
@Singleton
internal class RoomLibraryFeed private constructor(
    private val repository: LibraryRepository,
    private val progressDao: ProgressDao,
    private val reading: LibraryReading,
    private val pageViews: PageViewDao,
    private val appPrefsSource: AppPrefsSource,
    private val remoteServerDao: RemoteServerDao?,
    @Suppress("UNUSED_PARAMETER") internalTag: Unit,
) : LibraryFeed {

    @Inject constructor(
        repository: LibraryRepository,
        progressDao: ProgressDao,
        reading: LibraryReading,
        pageViews: PageViewDao,
        appPrefsSource: AppPrefsSource,
        remoteServerDao: RemoteServerDao,
    ) : this(repository, progressDao, reading, pageViews, appPrefsSource, remoteServerDao, Unit)

    internal constructor(
        repository: LibraryRepository,
        progressDao: ProgressDao,
        reading: LibraryReading,
        pageViews: PageViewDao,
        appPrefsSource: AppPrefsSource,
    ) : this(repository, progressDao, reading, pageViews, appPrefsSource, null, Unit)

    override val capabilities = LibraryCapabilities(
        canFavorite = true,
        canMarkRead = true,
        // No repository delete exists, and inventing one that removes a user's files from disk
        // is not a call this lane should make. See delete.
        canDelete = false,
    )

    override fun observeHasRemoteServers(): Flow<Boolean> =
        remoteServerDao?.observeAll()?.map { it.isNotEmpty() }?.distinctUntilChanged()
            ?: flowOf(false)

    override fun observeBooks(): Flow<List<LibraryBookUi>> =
        combine(
            repository.observeLibrary(),
            progressDao.observeAll(),
            pageViews.observeLastRead(),
            appPrefsSource.appPrefs,
            remoteServerDao?.observeAll() ?: flowOf(emptyList()),
        ) { books, progress, views, prefs, servers ->
            // Index the positions once, then look up per book: scanning the progress table per
            // row instead would be quadratic on a large library.
            val byIdentity = progress.associateBy { it.bookId }
            val lastViews = views.associate { it.bookKey to it.atEpochMs }
            val serverLabels = servers.associate { server ->
                server.id to resolveServerDisplayName(server.label, server.host, server.share)
            }
            // Deduplicated before mapping, so the expensive part runs once per book that is shown.
            // Remote (SMB) books and books with reading progress must never be hidden by the local
            // generic-archive scan filter (#19).
            books.filter { it.isShown(prefs) || it.sourceType != SOURCE_TYPE_LOCAL || it.contentKey in byIdentity }
                .deduplicatedByIdentity()
                .map { it.toUi(byIdentity, lastViews, prefs, serverLabels) }
            // Mapping thousands of rows is real work and Room emits on its own executor; Default
            // keeps it off both the main thread and Room's.
        }.flowOn(Dispatchers.Default)

    override suspend fun search(query: String): List<LibraryBookUi> {
        val progress = progressDao.observeAll().first().associateBy { it.bookId }
        val prefs = appPrefsSource.currentAppPrefs()
        val lastViews = pageViews.observeLastRead().first().associate { it.bookKey to it.atEpochMs }
        val serverLabels = remoteServerDao?.observeAll()?.first().orEmpty().associate { server ->
            server.id to resolveServerDisplayName(server.label, server.host, server.share)
        }
        // The DAO is the source of truth for what matches (series, title, path, and — since a SAF
        // book's path is a percent-encoded document Uri — the encoded query too). Filtering again
        // here could only ever remove rows the DAO already chose correctly, never add the ones it
        // missed, so a full parsed-label search (e.g. #1 vs stored 001) stays noted for M5 instead.
        return repository.search(query)
            .filter { it.isShown(prefs) || it.sourceType != SOURCE_TYPE_LOCAL || it.contentKey in progress }
            .deduplicatedByIdentity()
            .map { it.toUi(progress, lastViews, prefs, serverLabels) }
    }

    /**
     * Sets or clears the favourite flag on a selection (§5.1 favourites shelf).
     *
     * The flag is a column on the book row rather than a side table, which is why
     * [com.inkvault.core.data.LibraryDao.upsertPreservingAddedAt] has to carry it across a
     * rescan the same way it carries `addedAt`: everything else about a book is re-derived from
     * disk, but this the user set.
     */
    override suspend fun setFavorite(paths: Set<String>, favorite: Boolean): LibraryNotice {
        if (paths.isEmpty()) return LibraryNotice.BatchApplied(count = 0, skipped = 0)
        val known = repository.observeLibrary().first().map { it.path }.toSet()
        val targets = paths.filter { it in known }
        targets.forEach { repository.upsertFavorite(it, favorite) }
        return LibraryNotice.BatchApplied(count = targets.size, skipped = paths.size - targets.size)
    }

    /**
     * Marks a selection read, or clears its position.
     *
     * What to write is decided by [planSetRead], which knows that a container's page count is
     * unknown to the scanner and known to the reader — trusting the scan alone made Mark read on
     * an opened 45-page CBR always answer "needs opening first", and Mark unread then overwrote
     * the 45 with a 0.
     */
    override suspend fun setRead(paths: Set<String>, read: Boolean): LibraryNotice {
        if (paths.isEmpty()) return LibraryNotice.BatchApplied(count = 0, skipped = 0)
        val byPath = repository.observeLibrary().first().associateBy { it.path }
        val stored = progressDao.observeAll().first().associateBy { it.bookId }
        val known = paths.mapNotNull { byPath[it] }
        val plan = planSetRead(
            targets = known.map { book ->
                ReadTarget(
                    bookId = book.contentKey,
                    scannedPageCount = book.pageCount,
                    storedPageCount = stored[book.contentKey]?.pageCount,
                )
            },
            read = read,
        )
        val stamp = System.currentTimeMillis()
        for (write in plan.writes) {
            if (read) {
                progressDao.upsert(ReadingProgress(write.bookId, write.pageIndex, write.pageCount, stamp))
            } else {
                reading.markUnread(write.bookId, write.pageCount)
            }
        }
        // A path the library no longer holds is reported, not silently dropped from the count.
        return LibraryNotice.BatchApplied(
            count = plan.writes.size,
            skipped = plan.skipped + (paths.size - known.size),
        )
    }

    override suspend fun delete(paths: Set<String>): LibraryNotice =
        LibraryNotice.BatchUnsupported(UnsupportedReason.DELETE_NOT_IMPLEMENTED)

    private fun LibraryBook.toUi(
        progress: Map<String, ReadingProgress>,
        lastViews: Map<String, Long>,
        prefs: AppPrefs,
        serverLabels: Map<String, String>,
    ): LibraryBookUi {
        val position = progress[contentKey]
        return LibraryBookUi(
            path = path,
            displayName = displayNameOf(this, prefs.useOriginalFilename),
            originalFilename = fileName.ifEmpty { BookPath.nameOf(path) },
            series = series,
            sizeBytes = sizeBytes,
            lastModified = lastModified,
            addedAt = addedAt,
            // The scanner leaves a container's count null; a position row knows it once opened.
            pageCount = pageCount ?: position?.pageCount?.takeIf { it > 0 },
            currentPage = position?.pageIndex,
            isFavorite = isFavorite,
            format = format,
            // The privacy switch is for PDFs (identity cards, certificates); a book's cover is a cover.
            showCover = format != PDF_FORMAT || prefs.documentCovers,
            lastReadAt = position?.let { maxOf(it.updatedAt, lastViews[contentKey] ?: 0) },
            sourceType = sourceType,
            serverId = serverId,
            serverLabel = serverId?.let(serverLabels::get)?.takeIf(String::isNotBlank),
            offlineStatus = offlineStatus,
        )
    }

    internal companion object {

        /**
         * Rebuilds the scanner's [ParsedName] so the library labels a book exactly as the rest of
         * the app does. The persisted columns are that parse, taken apart by Room; putting them
         * back together beats a second copy of the formatting rules that would drift from it.
         *
         * §5.1's "use original filename" switch short-circuits the rebuild: the raw filename is
         * the label for both display and search, which is what the switch's "escape hatch" means.
         */
        fun displayNameOf(book: LibraryBook, useOriginalFilename: Boolean): String {
            val file = book.fileName.ifEmpty { BookPath.nameOf(book.path) }
            if (useOriginalFilename) return file
            // A document is titled by its file name, extension dropped. The comic parser read a PDF
            // named "2025-08-09 22-52-06" as issue #2025 of a series called "08-09 22-52-06".
            // A text EPUB's parsed name is already its title; only a PDF is named like a file.
            if (book.format == PDF_FORMAT && book.fileName.isNotEmpty()) return file.substringBeforeLast('.')
            val parsed = ParsedName(
                series = book.series,
                issue = book.issue?.let { value -> IssueNumber(value, book.issueRaw ?: value.toString()) },
                volume = book.volume,
                year = book.year,
                title = book.title,
                originalFilename = BookPath.nameOf(book.path),
            ).displayName
            return stripKnownContainerExtension(parsed)
        }

        /** Strips trailing comic/archive extensions (e.g. `01.zip` -> `01`) when displaying clean titles. */
        fun stripKnownContainerExtension(name: String): String {
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.lastIndex) return name
            val ext = name.substring(dot + 1).lowercase()
            return if (ext in STRIPPABLE_EXTENSIONS) name.substring(0, dot) else name
        }

        private val STRIPPABLE_EXTENSIONS = setOf("zip", "cbz", "cbr", "cb7", "cbt", "rar", "7z", "tar", "pdf", "epub")
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class LibraryFeedModule {

    /**
     * The screens depend on [LibraryFeed], never on Room. That is what lets the state layer stay
     * plain Kotlin, and what lets tests hand the ViewModel a fake without a database.
     */
    @Binds
    abstract fun bindLibraryFeed(impl: RoomLibraryFeed): LibraryFeed

    companion object {
        /**
         * Dagger calls [LibraryViewModel]'s constructor with every argument explicit — it never
         * sees Kotlin default values — so `watcherFactory` needs a real binding here too, or the
         * app fails to build with a missing-binding error. [defaultWatcherFactory] is the same
         * implementation the constructor's default uses for plain (non-Hilt) callers.
         */
        @Provides
        fun provideWatcherFactory(): @JvmSuppressWildcards (File) -> Flow<LibraryChange> = defaultWatcherFactory()
    }
}

/** Archive formats that are not comic formats: a .zip may hold anything, a .cbz holds a comic. */
private val GENERIC_ARCHIVES = setOf("zip", "rar", "7z", "tar")

/**
 * Whether §5.1's two library switches let this row show. Both were stored and shown in settings
 * but never read, so every plain archive and image folder was listed whatever they said. Applied
 * here rather than at scan time so flipping a switch takes effect at once, with no rescan. A row
 * whose format is not known yet (scanned before the column existed) stays visible until its next
 * scan fills it in.
 */
internal fun LibraryBook.isShown(prefs: AppPrefs): Boolean = when {
    format == FOLDER_FORMAT || isImageFolder -> prefs.openImageFolders
    format in GENERIC_ARCHIVES -> prefs.openGenericArchives
    else -> true
}

private const val PDF_FORMAT = "pdf"
