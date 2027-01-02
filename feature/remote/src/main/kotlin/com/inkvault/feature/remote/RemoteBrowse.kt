package com.inkvault.feature.remote

import com.inkvault.core.scan.LibraryScanner
import com.inkvault.source.EntryFilter
import com.inkvault.source.NaturalOrder
import com.inkvault.remote.sync.FtpServer
import com.inkvault.remote.sync.RemoteServers
import com.inkvault.remote.sync.SmbServer
import com.inkvault.remote.sync.KavitaServer
import com.inkvault.remote.sync.KomgaServer
import com.inkvault.remote.sync.OpdsClient
import com.inkvault.remote.sync.OpdsServer
import com.inkvault.remote.sync.WebDavClient
import com.inkvault.remote.sync.WebDavServer
import java.io.IOException
import java.util.Locale
import javax.inject.Inject

/** One row in the folder browser: a subfolder, or a book file with its size and mtime. */
data class RemoteEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long = 0L,
)

/** Logical sort keys supported by [BrowseViewModel] and folder listing helpers. */
enum class BrowseSortOrder { NAME, LAST_MODIFIED, SIZE }

/**
 * Folder listing over the file backends (SMB/FTP). One method, one concern: the browse
 * ViewModel drives states, this only lists. Blocking on the network — callers stay on IO.
 */
interface RemoteBrowser {
    /** The server record's root folder, absolute: the listing start and the top of back nav. */
    suspend fun rootPath(serverId: String): String

    /** Human-readable server title (custom label, host/share, or host) for the top bar. */
    suspend fun serverTitle(serverId: String): String = ""

    /** Display rows for [path]: subfolders plus book files, folders first, sorted by name. */
    @Throws(IOException::class)
    suspend fun listDir(serverId: String, path: String): List<RemoteEntry>

    /**
     * Runs [block] with a reusable directory-listing function bound to one resolved server session,
     * avoiding per-subdirectory server lookups and transport churn during recursive scans.
     */
    suspend fun <T> withListingSession(
        serverId: String,
        block: suspend (listDir: suspend (String) -> List<RemoteEntry>) -> T,
    ): T = block { path -> listDir(serverId, path) }
}

/**
 * Dispatches a folder listing to the backend owning its server id, like
 * [RemoteBackendResolver] does for opens. Sync (Komga/Kavita) servers hold no files, and
 * an unknown id is a stale-link caller bug — both throw, like the opener, for the
 * browser's generic error path. One transport per listing pass, closed before returning.
 */
class RemoteListingResolver @Inject constructor(
    private val servers: RemoteServers,
    private val smb: SmbBookBackend,
    private val ftp: FtpBookBackend,
) : RemoteBrowser {

    override suspend fun serverTitle(serverId: String): String {
        val server = servers.current().firstOrNull { it.id == serverId } ?: return ""
        if (server.label.isNotBlank()) return server.label.trim()
        return when (server) {
            is SmbServer -> if (server.share.isNotBlank()) "${server.host}/${server.share}" else server.host
            is FtpServer -> server.host
            is WebDavServer -> server.baseUrl
            is OpdsServer -> server.baseUrl
            is KomgaServer -> server.baseUrl
            is KavitaServer -> server.baseUrl
        }
    }

    override suspend fun rootPath(serverId: String): String =
        when (val server = current(serverId)) {
            is SmbServer -> if (server.share.isBlank()) ROOT_PATH else absolutePath(server.path.ifBlank { ROOT_PATH })
            is FtpServer -> absolutePath(server.path.ifBlank { ROOT_PATH })
            is WebDavServer, is OpdsServer -> ROOT_PATH
            is KomgaServer,
            is KavitaServer,
            -> throw IOException("sync servers hold no files: $serverId")
        }

    override suspend fun <T> withListingSession(
        serverId: String,
        block: suspend (listDir: suspend (String) -> List<RemoteEntry>) -> T,
    ): T {
        val server = current(serverId)
        return if (server is SmbServer && server.share.isNotBlank()) {
            smb.listingTransport(server).use { transport ->
                block { path ->
                    rejectEscape(path)
                    transport.listDir(path).map { it.toEntry(path) }.toDisplayRows()
                }
            }
        } else {
            block { path -> listDir(serverId, path) }
        }
    }

    override suspend fun listDir(serverId: String, path: String): List<RemoteEntry> {
        rejectEscape(path)
        return when (val server = current(serverId)) {
            is SmbServer -> {
                if (server.share.isBlank()) {
                    if (path == ROOT_PATH) {
                        smb.listShares(server).map { it.toEntry(ROOT_PATH) }.toDisplayRows()
                    } else {
                        val (share, innerPath) = splitShareAndPath(path)
                        smb.listingTransport(server, shareOverride = share).use { transport ->
                            transport.listDir(innerPath).map { it.toEntry(path) }
                        }.toDisplayRows()
                    }
                } else {
                    smb.listingTransport(server).use { transport ->
                        transport.listDir(path).map { it.toEntry(path) }
                    }.toDisplayRows()
                }
            }
            is FtpServer -> {
                ftp.listingTransport(server).use { transport ->
                    transport.listDir(path).map { it.toEntry(path) }
                }.toDisplayRows()
            }
            is WebDavServer -> {
                WebDavClient.listDirectory(
                    baseUrl = server.baseUrl,
                    path = path,
                    username = server.username,
                ).map { entry ->
                    RemoteEntry(
                        name = entry.name,
                        path = entry.href,
                        isDirectory = entry.isDirectory,
                        sizeBytes = entry.sizeBytes,
                        lastModifiedMs = entry.lastModifiedMs,
                    )
                }.toDisplayRows()
            }
            is OpdsServer -> {
                val targetUrl = if (path == ROOT_PATH) server.baseUrl else path.removePrefix("/")
                OpdsClient.fetchFeed(
                    feedUrl = targetUrl,
                    username = server.username,
                ).entries.map { entry ->
                    RemoteEntry(
                        name = entry.title,
                        path = entry.subsectionUrl ?: entry.acquisitionUrl ?: "/${entry.id}",
                        isDirectory = entry.isNavigation,
                        sizeBytes = 0L,
                    )
                }
            }
            is KomgaServer,
            is KavitaServer,
            -> throw IOException("sync servers hold no files: $serverId")
        }
    }

    private suspend fun current(serverId: String) =
        servers.current().firstOrNull { it.id == serverId }
            ?: throw IOException("unknown remote server: $serverId")

    private fun rejectEscape(path: String) {
        if (!path.startsWith("/") || path.split('/').any { it == PARENT_SEGMENT }) {
            throw IOException("invalid remote path: $path")
        }
    }

    private fun com.inkvault.remote.smb.SmbEntry.toEntry(parent: String): RemoteEntry =
        RemoteEntry(name, join(parent, name), isDirectory, sizeBytes, lastModifiedMs)

    private fun com.inkvault.remote.ftp.FtpEntry.toEntry(parent: String): RemoteEntry =
        RemoteEntry(name, join(parent, name), isDirectory, sizeBytes)

    private companion object {
        const val PARENT_SEGMENT = ".."
    }
}

/** Absolute child path: the parent is already absolute, the name is a sieved base name. */
internal fun join(parent: String, name: String): String =
    parent.trimEnd('/') + "/" + name

/**
 * Display rows: folders plus book files only, folders first, each by lowercase name.
 * Anything else the server holds (playlists, covers, text files) is not openable here.
 *
 * Two guards live here, where both backends converge: hostile base names die in
 * [isDisplayName] (FTP has no mapper sieve — only SMB's mapper sieves today — so an
 * FTP `..` would otherwise become a tile that walks out of the share), and rows
 * de-duplicate by path (SMB2 enumeration is no atomic snapshot, so a rename-and-
 * replace mid-listing can genuinely repeat a name, and duplicate Compose keys throw
 * at composition time without any hostile server at all).
 */
internal fun List<RemoteEntry>.toDisplayRows(): List<RemoteEntry> =
    filter { isDisplayName(it.name) }
        .filter { it.isDirectory || isBookFile(it.name) }
        .sortedWith(compareBy<RemoteEntry> { !it.isDirectory }.thenBy(NaturalOrder) { it.name })
        .distinctBy { it.path }

/**
 * Hostile-name sieve: empty, dots, over-long, path-carrying. Mirrors SMB's
 * `isListableName` rules (and its 255 cap) so both backends enforce the same shape
 * at the convergence point regardless of what each mapper does.
 */
internal fun isDisplayName(name: String): Boolean {
    if (name.isEmpty() || name == "." || name == "..") return false
    if (name.length > MAX_DISPLAY_NAME_LENGTH) return false
    if (name.contains('/')) return false
    return true
}

internal const val MAX_DISPLAY_NAME_LENGTH = 255

internal fun isBookFile(name: String): Boolean {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return extension in LibraryScanner.CONTAINER_EXTENSIONS
}

/** True when [name] is a supported scatter-image page file (excluding archiver litter). */
internal fun isImageFile(name: String): Boolean = EntryFilter.isPage(name)

/** Counts non-directory image entries suitable for opening as a remote folder book. */
internal fun countScatterImages(entries: List<RemoteEntry>): Int =
    entries.count { !it.isDirectory && isImageFile(it.name) }

/** Sorts [RemoteEntry] rows with directories first by [order] and direction. */
internal fun List<RemoteEntry>.sortedByOrder(
    order: BrowseSortOrder,
    ascending: Boolean = true,
): List<RemoteEntry> {
    val comparator = when (order) {
        BrowseSortOrder.NAME -> if (ascending) {
            compareBy<RemoteEntry> { !it.isDirectory }.thenBy(NaturalOrder) { it.name }
        } else {
            compareBy<RemoteEntry> { !it.isDirectory }.thenByDescending(NaturalOrder) { it.name }
        }
        BrowseSortOrder.LAST_MODIFIED -> if (ascending) {
            compareBy<RemoteEntry> { !it.isDirectory }
                .thenBy { it.lastModifiedMs }
                .thenBy(NaturalOrder) { it.name }
        } else {
            compareBy<RemoteEntry> { !it.isDirectory }
                .thenByDescending { it.lastModifiedMs }
                .thenBy(NaturalOrder) { it.name }
        }
        BrowseSortOrder.SIZE -> if (ascending) {
            compareBy<RemoteEntry> { !it.isDirectory }
                .thenBy { it.sizeBytes }
                .thenBy(NaturalOrder) { it.name }
        } else {
            compareBy<RemoteEntry> { !it.isDirectory }
                .thenByDescending { it.sizeBytes }
                .thenBy(NaturalOrder) { it.name }
        }
    }
    return sortedWith(comparator)
}
