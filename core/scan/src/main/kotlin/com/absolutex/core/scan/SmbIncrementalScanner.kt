package com.absolutex.core.scan

import com.absolutex.source.EntryFilter
import com.absolutex.source.FilenameParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/**
 * Backend-agnostic metadata for one entry inside a remote directory listing.
 *
 * [lastModifiedMs] comes from SMB `FileIdBothDirectoryInformation.lastWriteTime` (or equivalent).
 * A value `<= 0L` means the server did not report a reliable modification timestamp.
 */
data class RemoteScanEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L,
)

/**
 * Persisted direct-children snapshot for a single remote directory.
 *
 * SMB updates a directory's `lastWriteTime` only when its direct children are added or removed,
 * so reusing a snapshot skips re-listing that directory itself while still checking its known
 * subdirectories level by level.
 */
data class DirSnapshot(
    val path: String,
    val lastModifiedMs: Long,
    val entries: List<RemoteScanEntry>,
)

/**
 * Outcome of an incremental remote tree scan.
 *
 * Scan Safety invariant: [allowStaleDeletion] is `true` if and only if the entire tree completed
 * with zero read, timeout, permission, or cancellation errors ([completedCleanly] &&
 * [failedDirs].isEmpty()).
 */
data class SmbScanResult(
    val discoveredBooks: List<ScannedBook>,
    val updatedSnapshots: Map<String, DirSnapshot>,
    val completedCleanly: Boolean,
    val failedDirs: List<String>,
    val allowStaleDeletion: Boolean,
)

/** Backend-agnostic directory listing callback, testable with an in-memory map on the JVM. */
fun interface RemoteDirectoryLister {
    suspend fun listDirectory(path: String): List<RemoteScanEntry>
}

/**
 * Incremental remote directory scanner enforcing strict SMB Scan Safety (§2.7).
 *
 * Reuses [LibraryScanner]'s junk/hidden filters, container extension whitelist, and loose-image
 * folder rule so remote mounts classify books identically to local and SAF scans.
 */
class SmbIncrementalScanner(
    private val includeHidden: Boolean = false,
) {

    /**
     * Walks the mount rooted at [rootPath] using [previousSnapshots] to avoid re-listing
     * unchanged directories.
     *
     * @param rootPath mount root path to start walking from.
     * @param previousSnapshots previously recorded per-directory snapshots keyed by directory path.
     * @param lister lists direct children of a remote directory.
     * @param rootLastModifiedMs optional fresh `lastModifiedMs` for [rootPath].
     * @param statLastModifiedMs optional lightweight metadata lookup returning a directory's
     *   current `lastModifiedMs`. When provided, unchanged directories can skip [listDirectory]
     *   while still probing nested subdirectories for changes.
     */
    suspend fun scan(
        rootPath: String,
        previousSnapshots: Map<String, DirSnapshot> = emptyMap(),
        lister: RemoteDirectoryLister,
        rootLastModifiedMs: Long? = null,
        statLastModifiedMs: (suspend (String) -> Long?)? = null,
    ): SmbScanResult {
        val books = ArrayList<ScannedBook>()
        val updatedSnapshots = LinkedHashMap<String, DirSnapshot>()
        val failedDirs = ArrayList<String>()
        val seenDirs = HashSet<String>()
        var cancelled = false

        val rootName = rootPath.trimEnd('/').substringAfterLast('/').ifEmpty { rootPath }

        suspend fun walk(
            dirPath: String,
            dirName: String,
            freshLastModifiedMs: Long?,
            depth: Int,
        ) {
            if (cancelled) return
            if (depth > MAX_DEPTH || !seenDirs.add(dirPath)) return

            try {
                currentCoroutineContext().ensureActive()
            } catch (_: CancellationException) {
                failedDirs.add(dirPath)
                cancelled = true
                return
            }

            val prev = previousSnapshots[dirPath]

            // Obtain a fresh timestamp if the parent listing did not already provide one.
            val currentMtime: Long? = if (freshLastModifiedMs != null && freshLastModifiedMs > 0L) {
                freshLastModifiedMs
            } else if (statLastModifiedMs != null) {
                try {
                    statLastModifiedMs(dirPath)
                } catch (_: CancellationException) {
                    failedDirs.add(dirPath)
                    prev?.let { updatedSnapshots[dirPath] = it }
                    cancelled = true
                    return
                } catch (_: Exception) {
                    failedDirs.add(dirPath)
                    prev?.let { updatedSnapshots[dirPath] = it }
                    return
                }
            } else {
                null
            }

            val canReuseSnapshot = prev != null &&
                currentMtime != null &&
                currentMtime > 0L &&
                prev.lastModifiedMs > 0L &&
                prev.lastModifiedMs == currentMtime

            val children: List<RemoteScanEntry>
            val childrenAreFresh: Boolean
            if (canReuseSnapshot) {
                children = prev!!.entries
                updatedSnapshots[dirPath] = prev
                childrenAreFresh = false
            } else {
                children = try {
                    lister.listDirectory(dirPath)
                } catch (_: CancellationException) {
                    failedDirs.add(dirPath)
                    prev?.let { updatedSnapshots[dirPath] = it }
                    cancelled = true
                    return
                } catch (_: IOException) {
                    failedDirs.add(dirPath)
                    prev?.let { updatedSnapshots[dirPath] = it }
                    return
                } catch (_: SecurityException) {
                    failedDirs.add(dirPath)
                    prev?.let { updatedSnapshots[dirPath] = it }
                    return
                } catch (_: Exception) {
                    failedDirs.add(dirPath)
                    prev?.let { updatedSnapshots[dirPath] = it }
                    return
                }

                val recordedMtime = currentMtime?.takeIf { it > 0L } ?: 0L
                updatedSnapshots[dirPath] = DirSnapshot(
                    path = dirPath,
                    lastModifiedMs = recordedMtime,
                    entries = children,
                )
                childrenAreFresh = true
            }

            val visible = children.filterNot {
                LibraryScanner.shouldSkip(it.name, it.isDirectory, includeHidden)
            }
            val (subdirs, files) = visible.partition { it.isDirectory }

            for (file in files) {
                if (EntryFilter.extensionOf(file.name) in LibraryScanner.CONTAINER_EXTENSIONS) {
                    books.add(
                        ScannedBook(
                            path = file.path,
                            displayName = file.name,
                            sizeBytes = file.sizeBytes,
                            parsed = FilenameParser.parse(file.name),
                        ),
                    )
                }
            }

            // Same rule as LibraryScanner & SafScanner: >= 2 images and no subfolders = one book.
            val images = files.filter { EntryFilter.isPage(it.name) }
            if (subdirs.isEmpty() && images.size >= LibraryScanner.MIN_IMAGES_FOR_FOLDER_BOOK) {
                books.add(
                    ScannedBook(
                        path = dirPath,
                        displayName = dirName,
                        sizeBytes = images.sumOf { it.sizeBytes },
                        parsed = FilenameParser.parse(dirName),
                        isImageFolder = true,
                        imageCount = images.size,
                    ),
                )
                return
            }

            for (sub in subdirs) {
                val subFreshMtime = if (childrenAreFresh && sub.lastModifiedMs > 0L) {
                    sub.lastModifiedMs
                } else {
                    null
                }
                walk(
                    dirPath = sub.path,
                    dirName = sub.name,
                    freshLastModifiedMs = subFreshMtime,
                    depth = depth + 1,
                )
                if (cancelled) return
            }
        }

        walk(
            dirPath = rootPath,
            dirName = rootName,
            freshLastModifiedMs = rootLastModifiedMs,
            depth = 0,
        )

        val completedCleanly = !cancelled && failedDirs.isEmpty()
        return SmbScanResult(
            discoveredBooks = books,
            updatedSnapshots = updatedSnapshots,
            completedCleanly = completedCleanly,
            failedDirs = failedDirs,
            allowStaleDeletion = completedCleanly,
        )
    }

    companion object {
        /** Depth guard matching [SafScanner] so cyclic mounts cannot recurse forever. */
        const val MAX_DEPTH = 16
    }
}
