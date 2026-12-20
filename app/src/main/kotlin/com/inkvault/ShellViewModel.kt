package com.inkvault

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.util.Log
import com.inkvault.core.data.ContentResolverTree
import com.inkvault.core.data.LibraryBook
import com.inkvault.core.data.LibraryRepository
import com.inkvault.core.data.NextBook
import com.inkvault.core.data.OpenedBooks
import com.inkvault.core.data.ReadFailures
import com.inkvault.core.data.ScanStatus
import com.inkvault.core.data.runCatchingCancellable
import com.inkvault.core.data.settings.SettingsWriter
import com.inkvault.core.scan.TreeEntry
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.inkvault.core.data.LastBookStore
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.data.settings.AppPrefsSource
import com.inkvault.core.data.settings.ReaderPrefsSource
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "Shell"

@HiltViewModel
// Every one of these is a distinct collaborator this shell coordinates; bundling them would only
// hide the list.
@Suppress("LongParameterList")
class ShellViewModel @Inject constructor(
    private val lastBookStore: LastBookStore,
    @ApplicationContext private val context: Context,
    private val library: LibraryRepository,
    private val tree: ContentResolverTree,
    private val writer: SettingsWriter,
    private val readerPrefs: ReaderPrefsSource,
    private val scanStatus: ScanStatus,
    private val openedBooks: OpenedBooks,
    prefs: AppPrefsSource,
) : ViewModel() {

    /**
     * Adds a folder the user granted and scans it (§5.1).
     *
     * The grant is persisted first: a location the app cannot reopen after a reboot is worse than
     * no location, because the library would keep its books and never be able to open one.
     */
    fun addLocation(treeUri: Uri) {
        viewModelScope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }.onFailure { Log.w(TAG, "persistable grant refused for a location: ${it.javaClass.name}") }
            if (context.contentResolver.persistedUriPermissions.none { it.uri == treeUri }) {
                Log.w(TAG, "grant not persisted; not adding this location")
                return@launch
            }
            val location = treeUri.toString()
            // Announced before the location is saved: the library reads "a folder exists" from the
            // saved list, and must never see that without also seeing the scan that is about to run.
            scanStatus.started(listOf(location))
            try {
                writer.updateApp { it.copy(locations = it.locations + location) }
                scan(treeUri)
            } finally {
                scanStatus.abandoned(listOf(location))
            }
        }
    }

    /**
     * Rescans every stored location. Cheap to call: a scan only writes rows whose content changed,
     * and a location whose grant is gone is dropped rather than scanned into nothing.
     */
    fun rescanLocations() {
        viewModelScope.launch {
            val stored = appPrefs.filterNotNull().first().locations
            val held = context.contentResolver.persistedUriPermissions.map { it.uri.toString() }.toSet()
            val (live, dead) = stored.partition { it in held }
            if (dead.isNotEmpty()) writer.updateApp { it.copy(locations = it.locations - dead.toSet()) }
            // All announced up front, so the gap between one location's scan and the next never
            // reads as "finished with nothing found".
            scanStatus.started(live)
            try {
                live.forEach { scan(Uri.parse(it)) }
            } finally {
                scanStatus.abandoned(live)
            }
        }
    }

    private suspend fun scan(treeUri: Uri) {
        val name = DocumentsContract.getTreeDocumentId(treeUri).substringAfterLast('/')
        val root = TreeEntry(uri = treeUri.toString(), name = name, isDirectory = true)
        val failures = ReadFailures()
        // scanTree is a suspend collect, so a plain runCatching here would swallow a delivered
        // CancellationException: a cancelled scan would log "scan failed" and return normally,
        // leaving the caller's job completed instead of cancelled. runCatchingCancellable
        // rethrows cancellation before it can be captured (see its KDoc and test in :core:data).
        val result = runCatchingCancellable {
            library.scanTree(root, tree.reporting(failures), failures = failures)
        }
            // The class only: an exception's message can carry the folder's Uri.
            .onFailure { Log.w(TAG, "scan failed: ${it.javaClass.name}") }
            .getOrNull()
        // A folder that could not be read is not an empty one, and the library says which.
        scanStatus.finished(root.uri, unreadable = result == null || failures.any)
        if (result != null) Log.i(TAG, "scanned a location: ${result.found} books, ${result.removed} gone")
    }

    /**
     * Records a file the user picked on its own, so it shows up in the library and in Recent.
     * Only a file whose grant survived a restart is recorded: a row for a file the app can no
     * longer open after a restart would be a dead entry.
     */
    fun recordPickedFile(uri: Uri) {
        viewModelScope.launch {
            val info = withContext(Dispatchers.IO) { context.openableInfo(uri) } ?: return@launch
            runCatchingCancellable { openedBooks.record(uri.toString(), info.name, info.sizeBytes) }
                .onFailure { Log.w(TAG, "could not record an opened file: ${it.javaClass.name}") }
        }
    }

    /**
     * Theme settings, null until the store has been read once. The splash stays up while it is
     * null, so a dark or true-black user never sees a light first frame flash before the stored
     * value lands.
     */
    val appPrefs: StateFlow<AppPrefs?> = prefs.appPrefs.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * The book to reopen on launch (§5.2), or null.
     *
     * Checked, not just remembered: a grant can outlive the file it was granted for, and resuming
     * into "Couldn't open this book" is a worse first screen than the library. A book that no
     * longer opens is forgotten here, so the next launch goes straight home.
     */
    suspend fun resumableBook(): Uri? {
        val saved = lastBookStore.get() ?: return null
        val uri = Uri.parse(saved)
        // Opening it IS the check: a document a library scan found lives under a granted TREE
        // Uri, never its own entry in persistedUriPermissions, so matching that list by exact Uri
        // rejected every book opened from the library, the app's main route. A failed open — the
        // grant is gone, or the file is gone — throws or returns null either way, and this catches
        // both, which a persistedUriPermissions lookup alone cannot: it only ever proves a grant
        // exists, never that the document under it still does.
        val readable = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.close() }.isSuccess
        }
        if (!readable) {
            clearLastBook(saved)
            return null
        }
        return uri
    }

    /**
     * The book after [currentBookId] (§5.2 auto-advance), by the stored scope and order — or null
     * when auto-advance is off, the current book is not one the library knows, or it is the last
     * one in scope. Off the main thread: a library can run to several thousand rows, and this is
     * called from the reader's own turn-forward gesture.
     */
    suspend fun nextBook(currentBookId: String, onlyWhenAutoAdvancing: Boolean = true): LibraryBook? {
        val prefs = readerPrefs.currentReaderPrefs()
        if (onlyWhenAutoAdvancing && !prefs.autoAdvance) return null
        return withContext(Dispatchers.Default) {
            val books = library.search("")
            val current = books.firstOrNull { it.contentKey == currentBookId } ?: return@withContext null
            NextBook.after(current, books, prefs.nextBookScope, prefs.nextBookOrder)
        }
    }

    suspend fun autoAdvances(): Boolean = readerPrefs.currentReaderPrefs().autoAdvance

    fun rememberBook(uri: String) {
        viewModelScope.launch { lastBookStore.set(uri) }
    }

    /**
     * Forgets the saved book AND releases its persistable grant, so a stale Uri never
     * accumulates grants the app no longer uses. Releasing a grant we don't hold throws
     * SecurityException — hence runCatching.
     */
    fun clearLastBook(uri: String? = null) {
        viewModelScope.launch {
            if (uri != null) {
                runCatching {
                    context.contentResolver.releasePersistableUriPermission(
                        Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            lastBookStore.clear()
        }
    }
}
