package com.inkvault.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.inkvault.model.BookIdentity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton

internal val Context.remoteFolderSnapshotDataStore by preferencesDataStore(name = "remote_folder_snapshots")

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class RemoteFolderSnapshotDataStore

/** Identifies a watched remote folder root on a specific server. */
data class WatchedFolderKey(
    val serverId: String,
    val path: String,
) {
    val normalizedPath: String = normalizeRemoteFolderPath(path)
}

/** A remote comic/PDF/EPUB file found during a recursive walk of a watched folder. */
data class RemoteDiscoveredFile(
    val serverId: String,
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val readerUri: String,
)

/**
 * A newly added file discovered inside a baselined watched remote folder.
 * Only files added *after* the folder's initial recursive baseline are recorded here.
 */
data class StoredRemoteArrival(
    val serverId: String,
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val discoveredAtMs: Long,
    val readerUri: String,
) {
    val contentKey: String
        get() = BookIdentity.of(name, sizeBytes)
}

/** Sync status exposed by [RemoteUnreadSyncEngine] for Home refresh indicators. */
data class RemoteUnreadSyncState(
    val refreshing: Boolean = false,
    val lastSyncedAtMs: Long = 0L,
    val offlineError: Boolean = false,
)

/**
 * Contract implemented in `:feature:remote` and consumed by `:feature:library` (via `:core:data`)
 * so Home can trigger recursive watched-folder syncs without creating a module cycle.
 */
interface RemoteUnreadSyncEngine {
    val state: StateFlow<RemoteUnreadSyncState>
    suspend fun refreshIfStale(force: Boolean = false)
    suspend fun dismissArrival(serverId: String, path: String)
    suspend fun dismissAllArrivals()
}

/** Normalizes any remote folder path to start with `/` and drop trailing `/` (except root `/`). */
fun normalizeRemoteFolderPath(path: String): String {
    val trimmed = path.trim()
    if (trimmed.isEmpty() || trimmed == "/") return "/"
    val withSlash = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    return withSlash.trimEnd('/').ifEmpty { "/" }
}

/** Returns the normalized parent directory of a remote file path (e.g. `/a/b/c.cbz` -> `/a/b`). */
fun parentDirOfRemotePath(filePath: String): String {
    val normalized = normalizeRemoteFolderPath(filePath)
    if (normalized == "/") return "/"
    val idx = normalized.lastIndexOf('/')
    return if (idx <= 0) "/" else normalized.substring(0, idx)
}

/**
 * True when [childPath] equals [ancestorPath] or lies strictly beneath it in the directory tree.
 * Safe against sibling prefix collisions (`/books2` is NOT inside `/books`).
 */
fun isDescendantOrSameRemotePath(childPath: String, ancestorPath: String): Boolean {
    val child = normalizeRemoteFolderPath(childPath)
    val ancestor = normalizeRemoteFolderPath(ancestorPath)
    if (ancestor == "/") return child.startsWith("/")
    return child == ancestor || child.startsWith("$ancestor/")
}

/**
 * Removes redundant child folders when a parent/ancestor folder on the same server is also
 * watched, guaranteeing each remote subtree is walked at most once per sync pass.
 */
fun pruneContainedWatchedFolders(folders: List<WatchedFolderKey>): List<WatchedFolderKey> {
    if (folders.size <= 1) {
        return folders.map { it.copy(path = it.normalizedPath) }.distinctBy { it.serverId to it.normalizedPath }
    }
    val kept = mutableListOf<WatchedFolderKey>()
    folders.groupBy { it.serverId }.forEach { (serverId, group) ->
        val sorted = group
            .map { WatchedFolderKey(serverId, it.normalizedPath) }
            .distinctBy { it.normalizedPath }
            .sortedBy { it.normalizedPath.length }
        val serverKept = mutableListOf<WatchedFolderKey>()
        for (candidate in sorted) {
            val covered = serverKept.any { ancestor ->
                isDescendantOrSameRemotePath(candidate.normalizedPath, ancestor.normalizedPath)
            }
            if (!covered) serverKept.add(candidate)
        }
        kept.addAll(serverKept)
    }
    return kept
}

/**
 * Attributes a discovered remote file to the most specific (deepest) watched folder that contains
 * it on the same server, so UI chips/badges reflect the exact starred subfolder without duplicates.
 */
fun attributeToDeepestWatchedFolder(
    serverId: String,
    filePath: String,
    watched: List<WatchedFolderKey>,
): WatchedFolderKey? {
    val parentDir = parentDirOfRemotePath(filePath)
    return watched
        .asSequence()
        .filter { it.serverId == serverId }
        .filter { isDescendantOrSameRemotePath(parentDir, it.normalizedPath) }
        .maxByOrNull { it.normalizedPath.length }
}

/** Cached directory metadata used to safely skip unchanged leaf subdirectories over SMB. */
data class WatchedDirMeta(
    val lastModifiedMs: Long,
    val hasSubdirs: Boolean,
)

/**
 * Per-server snapshot state persisted in DataStore JSON (zero Room schema churn).
 */
internal data class ServerFolderSnapshot(
    val baselinedRoots: Set<String> = emptySet(),
    val knownPaths: Set<String> = emptySet(),
    val newArrivals: List<StoredRemoteArrival> = emptyList(),
    val dismissedPaths: Set<String> = emptySet(),
    val dirMeta: Map<String, WatchedDirMeta> = emptyMap(),
)

/**
 * Pure state transition for a single recursive walk result. Separated from DataStore so every
 * edge case (initial silent baseline, genuine new arrival, adding a parent over a baselined child,
 * unchanged leaf pruning, deletion pruning, and dismissed items) is exhaustively unit-tested.
 */
@Suppress("LongParameterList", "CyclomaticComplexMethod")
internal fun reduceRecursiveWalkSnapshot(
    previous: ServerFolderSnapshot,
    serverId: String,
    scannedRoot: String,
    coveredWatchedRoots: List<String>,
    foundFiles: List<RemoteDiscoveredFile>,
    nowMs: Long,
    dirMetaUpdates: Map<String, WatchedDirMeta> = emptyMap(),
    prunedLeafDirs: Set<String> = emptySet(),
): ServerFolderSnapshot {
    val normalizedScannedRoot = normalizeRemoteFolderPath(scannedRoot)
    val normalizedCovered = coveredWatchedRoots.map(::normalizeRemoteFolderPath).toSet()
    val normalizedPruned = prunedLeafDirs.map(::normalizeRemoteFolderPath).toSet()
    val previouslyBaselined = previous.baselinedRoots
    val known = previous.knownPaths.toMutableSet()
    val dismissed = previous.dismissedPaths
    val foundByPath = foundFiles.associateBy { normalizeRemoteFolderPath(it.path) }

    // Keep existing arrivals outside this scanned root, inside pruned unchanged leaf dirs, or still
    // present on the NAS and not dismissed.
    val arrivalsByPath = LinkedHashMap<String, StoredRemoteArrival>()
    for (existing in previous.newArrivals) {
        val normPath = normalizeRemoteFolderPath(existing.path)
        if (normPath in dismissed) continue
        val parentDir = parentDirOfRemotePath(normPath)
        val insideScanned = isDescendantOrSameRemotePath(parentDir, normalizedScannedRoot)
        val insidePrunedLeaf = normalizedPruned.any { isDescendantOrSameRemotePath(parentDir, it) }
        if (!insideScanned || insidePrunedLeaf || normPath in foundByPath) {
            arrivalsByPath[normPath] = existing.copy(path = normPath)
        }
    }

    for ((normPath, file) in foundByPath) {
        val wasAlreadyKnown = normPath in known
        known.add(normPath)
        if (wasAlreadyKnown || normPath in dismissed) continue

        // Only files inside a root that had ALREADY completed its initial baseline count as new!
        val parentDir = parentDirOfRemotePath(normPath)
        val underPreviouslyBaselined = previouslyBaselined.any { baseRoot ->
            isDescendantOrSameRemotePath(parentDir, baseRoot)
        }
        if (underPreviouslyBaselined) {
            arrivalsByPath[normPath] = StoredRemoteArrival(
                serverId = serverId,
                path = normPath,
                name = file.name,
                sizeBytes = file.sizeBytes,
                lastModifiedMs = file.lastModifiedMs,
                discoveredAtMs = nowMs,
                readerUri = file.readerUri,
            )
        }
    }

    val mergedDirMeta = LinkedHashMap<String, WatchedDirMeta>(previous.dirMeta.size + dirMetaUpdates.size)
    for ((dirPath, meta) in previous.dirMeta) {
        val normDir = normalizeRemoteFolderPath(dirPath)
        val insideScanned = isDescendantOrSameRemotePath(normDir, normalizedScannedRoot)
        if (!insideScanned || normDir in normalizedPruned) {
            mergedDirMeta[normDir] = meta
        }
    }
    for ((dirPath, meta) in dirMetaUpdates) {
        mergedDirMeta[normalizeRemoteFolderPath(dirPath)] = meta
    }

    return ServerFolderSnapshot(
        baselinedRoots = previouslyBaselined + normalizedCovered + normalizedScannedRoot,
        knownPaths = known,
        newArrivals = arrivalsByPath.values.sortedByDescending { it.discoveredAtMs },
        dismissedPaths = dismissed,
        dirMeta = mergedDirMeta,
    )
}

/**
 * DataStore-backed persistence for watched remote folder baselines and detected new arrivals.
 */
@Singleton
class RemoteFolderSnapshotStore @Inject constructor(
    @RemoteFolderSnapshotDataStore private val store: DataStore<Preferences>,
) {

    fun observeNewArrivals(): Flow<List<StoredRemoteArrival>> =
        store.data.map { prefs ->
            decodeAllServers(prefs[KEY_SNAPSHOTS])
                .values
                .flatMap { it.newArrivals }
                .sortedWith(
                    compareByDescending<StoredRemoteArrival> { it.discoveredAtMs }
                        .thenByDescending { it.lastModifiedMs },
                )
        }

    fun observeLastSyncedAtMs(): Flow<Long> =
        store.data.map { prefs -> prefs[KEY_LAST_SYNCED] ?: 0L }

    suspend fun dirMetaForServer(serverId: String): Map<String, WatchedDirMeta> =
        decodeAllServers(store.data.first()[KEY_SNAPSHOTS])[serverId]?.dirMeta.orEmpty()

    @Suppress("LongParameterList")
    suspend fun applyRecursiveWalk(
        serverId: String,
        scannedRoot: String,
        coveredWatchedRoots: List<String>,
        foundFiles: List<RemoteDiscoveredFile>,
        nowMs: Long = System.currentTimeMillis(),
        dirMetaUpdates: Map<String, WatchedDirMeta> = emptyMap(),
        prunedLeafDirs: Set<String> = emptySet(),
    ) {
        store.edit { prefs ->
            val all = decodeAllServers(prefs[KEY_SNAPSHOTS]).toMutableMap()
            val prev = all[serverId] ?: ServerFolderSnapshot()
            all[serverId] = reduceRecursiveWalkSnapshot(
                previous = prev,
                serverId = serverId,
                scannedRoot = scannedRoot,
                coveredWatchedRoots = coveredWatchedRoots,
                foundFiles = foundFiles,
                nowMs = nowMs,
                dirMetaUpdates = dirMetaUpdates,
                prunedLeafDirs = prunedLeafDirs,
            )
            prefs[KEY_SNAPSHOTS] = encodeAllServers(all)
        }
    }

    /** Removes baselines and arrivals for folders that are no longer starred/pinned. */
    suspend fun pruneUnwatched(activeWatched: List<WatchedFolderKey>) {
        val byServer = activeWatched.groupBy({ it.serverId }, { it.normalizedPath })
        store.edit { prefs ->
            val all = decodeAllServers(prefs[KEY_SNAPSHOTS])
            val updated = LinkedHashMap<String, ServerFolderSnapshot>()
            for ((serverId, snap) in all) {
                val activeRoots = byServer[serverId].orEmpty()
                if (activeRoots.isEmpty()) continue
                val keptBaselined = snap.baselinedRoots.filter { base ->
                    activeRoots.any { active -> isDescendantOrSameRemotePath(base, active) }
                }.toSet()
                val keptArrivals = snap.newArrivals.filter { arrival ->
                    val parentDir = parentDirOfRemotePath(arrival.path)
                    activeRoots.any { active -> isDescendantOrSameRemotePath(parentDir, active) }
                }
                val keptKnown = snap.knownPaths.filter { knownPath ->
                    val parentDir = parentDirOfRemotePath(knownPath)
                    activeRoots.any { active -> isDescendantOrSameRemotePath(parentDir, active) }
                }.toSet()
                val keptDirs = snap.dirMeta.filterKeys { dirPath ->
                    activeRoots.any { active -> isDescendantOrSameRemotePath(dirPath, active) }
                }
                updated[serverId] = snap.copy(
                    baselinedRoots = keptBaselined,
                    knownPaths = keptKnown,
                    newArrivals = keptArrivals,
                    dirMeta = keptDirs,
                )
            }
            prefs[KEY_SNAPSHOTS] = encodeAllServers(updated)
        }
    }

    suspend fun dismissArrival(serverId: String, path: String) {
        val normPath = normalizeRemoteFolderPath(path)
        store.edit { prefs ->
            val all = decodeAllServers(prefs[KEY_SNAPSHOTS]).toMutableMap()
            val prev = all[serverId] ?: return@edit
            all[serverId] = prev.copy(
                newArrivals = prev.newArrivals.filterNot { normalizeRemoteFolderPath(it.path) == normPath },
                dismissedPaths = prev.dismissedPaths + normPath,
            )
            prefs[KEY_SNAPSHOTS] = encodeAllServers(all)
        }
    }

    suspend fun dismissAllArrivals() {
        store.edit { prefs ->
            val all = decodeAllServers(prefs[KEY_SNAPSHOTS]).toMutableMap()
            all.keys.toList().forEach { serverId ->
                val prev = all[serverId] ?: return@forEach
                val dismissed = prev.dismissedPaths + prev.newArrivals.map { normalizeRemoteFolderPath(it.path) }
                all[serverId] = prev.copy(
                    newArrivals = emptyList(),
                    dismissedPaths = dismissed,
                )
            }
            prefs[KEY_SNAPSHOTS] = encodeAllServers(all)
        }
    }

    suspend fun markSynced(nowMs: Long = System.currentTimeMillis()) {
        store.edit { prefs -> prefs[KEY_LAST_SYNCED] = nowMs }
    }

    private companion object {
        val KEY_SNAPSHOTS = stringPreferencesKey("watched_folder_snapshots_v1")
        val KEY_LAST_SYNCED = longPreferencesKey("watched_folder_last_synced_ms")

        fun encodeAllServers(map: Map<String, ServerFolderSnapshot>): String {
            val root = JSONObject()
            for ((serverId, snap) in map) {
                val obj = JSONObject()
                obj.put("baselined", JSONArray(snap.baselinedRoots.toList()))
                obj.put("known", JSONArray(snap.knownPaths.toList()))
                obj.put("dismissed", JSONArray(snap.dismissedPaths.toList()))
                val arrivals = JSONArray()
                snap.newArrivals.forEach { item ->
                    arrivals.put(
                        JSONObject()
                            .put("path", item.path)
                            .put("name", item.name)
                            .put("sizeBytes", item.sizeBytes)
                            .put("lastModifiedMs", item.lastModifiedMs)
                            .put("discoveredAtMs", item.discoveredAtMs)
                            .put("readerUri", item.readerUri),
                    )
                }
                obj.put("arrivals", arrivals)
                val dirsObj = JSONObject()
                for ((dirPath, meta) in snap.dirMeta) {
                    dirsObj.put(
                        dirPath,
                        JSONArray().put(meta.lastModifiedMs).put(meta.hasSubdirs),
                    )
                }
                obj.put("dirs", dirsObj)
                root.put(serverId, obj)
            }
            return root.toString()
        }

        fun decodeAllServers(raw: String?): Map<String, ServerFolderSnapshot> {
            if (raw.isNullOrBlank()) return emptyMap()
            return runCatching {
                val root = JSONObject(raw)
                val out = LinkedHashMap<String, ServerFolderSnapshot>()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val serverId = keys.next()
                    val obj = root.optJSONObject(serverId) ?: continue
                    out[serverId] = decodeServerSnapshot(serverId, obj)
                }
                out
            }.getOrDefault(emptyMap())
        }

        fun decodeServerSnapshot(serverId: String, obj: JSONObject): ServerFolderSnapshot {
            val arrivalsArr = obj.optJSONArray("arrivals")
            val arrivals = buildList {
                if (arrivalsArr != null) {
                    for (i in 0 until arrivalsArr.length()) {
                        arrivalsArr.optJSONObject(i)
                            ?.let { decodeArrival(serverId, it) }
                            ?.let(::add)
                    }
                }
            }
            return ServerFolderSnapshot(
                baselinedRoots = obj.optJSONArray("baselined").toStringSet(),
                knownPaths = obj.optJSONArray("known").toStringSet(),
                newArrivals = arrivals,
                dismissedPaths = obj.optJSONArray("dismissed").toStringSet(),
                dirMeta = decodeDirMeta(obj.optJSONObject("dirs")),
            )
        }

        fun decodeDirMeta(dirsObj: JSONObject?): Map<String, WatchedDirMeta> {
            if (dirsObj == null) return emptyMap()
            val out = LinkedHashMap<String, WatchedDirMeta>()
            val keys = dirsObj.keys()
            while (keys.hasNext()) {
                val dirPath = keys.next()
                val pair = dirsObj.optJSONArray(dirPath) ?: continue
                if (pair.length() >= 2) {
                    out[normalizeRemoteFolderPath(dirPath)] = WatchedDirMeta(
                        lastModifiedMs = pair.optLong(0, 0L),
                        hasSubdirs = pair.optBoolean(1, true),
                    )
                }
            }
            return out
        }

        fun decodeArrival(serverId: String, obj: JSONObject): StoredRemoteArrival? {
            val path = obj.optString("path").takeIf { it.isNotBlank() } ?: return null
            val name = obj.optString("name").takeIf { it.isNotBlank() } ?: return null
            val uri = obj.optString("readerUri").takeIf { it.isNotBlank() } ?: return null
            return StoredRemoteArrival(
                serverId = serverId,
                path = normalizeRemoteFolderPath(path),
                name = name,
                sizeBytes = obj.optLong("sizeBytes", 0L),
                lastModifiedMs = obj.optLong("lastModifiedMs", 0L),
                discoveredAtMs = obj.optLong("discoveredAtMs", 0L),
                readerUri = uri,
            )
        }

        fun JSONArray?.toStringSet(): Set<String> {
            if (this == null) return emptySet()
            val set = LinkedHashSet<String>(length())
            for (i in 0 until length()) {
                val s = optString(i)
                if (s.isNotBlank()) set.add(s)
            }
            return set
        }
    }
}
