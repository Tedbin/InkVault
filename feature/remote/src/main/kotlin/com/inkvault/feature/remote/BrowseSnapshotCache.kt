package com.inkvault.feature.remote

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Persisted snapshot of one remote directory listing for instant zero-flash cold starts. */
data class BrowseDirSnapshot(
    val rootPath: String,
    val serverTitle: String,
    val entries: List<RemoteEntry>,
)

/**
 * Lightweight disk-backed LRU cache of remote directory listings and per-server last-visited paths.
 *
 * Preloaded asynchronously into memory during `InkVaultApp.onCreate()` so both Favorite-folder
 * opens and Browse-tab server opens resolve their initial `BrowseState.Content` synchronously in
 * `BrowseViewModel`'s constructor (Frame 0, zero Loading blank frame, zero Main-thread I/O).
 *
 * Stored as an atomic JSON file in `cacheDir` rather than Room's `remote_dir_snapshot` table
 * because remote servers live in DataStore and Room's `remote_server` FK rejected every upsert.
 */
class BrowseSnapshotCache(
    private val file: File,
) {
    private val lock = Any()
    private val snapshots = LinkedHashMap<Pair<String, String>, BrowseDirSnapshot>(MAX_SNAPSHOTS, LOAD_FACTOR, true)
    private val lastPaths = HashMap<String, String>()
    private val serverTitles = HashMap<String, String>()
    @Volatile private var loaded = false

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "browse-snap-io").apply { isDaemon = true }
    }

    /** Loads persisted snapshots from disk once. Safe to call repeatedly from IO threads. */
    fun warmUp() {
        if (loaded) return
        val raw = runCatching { if (file.isFile) file.readText(Charsets.UTF_8) else null }.getOrNull()
        val parsed = raw?.let(::decodePayload)
        synchronized(lock) {
            if (!loaded) {
                if (parsed != null) {
                    parsed.lastPaths.forEach { (k, v) -> lastPaths.putIfAbsent(k, v) }
                    parsed.serverTitles.forEach { (k, v) -> serverTitles.putIfAbsent(k, v) }
                    parsed.snapshots.forEach { (k, v) -> snapshots.putIfAbsent(k, v) }
                    trimLocked()
                }
                loaded = true
            }
        }
    }

    fun lastPath(serverId: String): String? = synchronized(lock) { lastPaths[serverId] }

    fun serverTitle(serverId: String): String? = synchronized(lock) { serverTitles[serverId] }

    fun get(serverId: String, path: String): BrowseDirSnapshot? =
        synchronized(lock) { snapshots[serverId to path] }

    fun put(
        serverId: String,
        path: String,
        snapshot: BrowseDirSnapshot,
        recordAsLastPath: Boolean,
    ) {
        val payload = synchronized(lock) {
            loaded = true
            snapshots[serverId to path] = snapshot
            if (snapshot.serverTitle.isNotBlank()) {
                serverTitles[serverId] = snapshot.serverTitle
            }
            if (recordAsLastPath) {
                lastPaths[serverId] = path
            }
            trimLocked()
            encodePayloadLocked()
        }
        writer.execute { persistAtomic(payload) }
    }

    private fun trimLocked() {
        while (snapshots.size > MAX_SNAPSHOTS) {
            val eldest = snapshots.entries.iterator().next().key
            snapshots.remove(eldest)
        }
    }

    private fun persistAtomic(payload: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { e ->
            Log.w(TAG, "failed to persist browse snapshot cache", e)
        }
    }

    private fun encodePayloadLocked(): String {
        val root = JSONObject()
        val lastObj = JSONObject()
        lastPaths.forEach { (k, v) -> lastObj.put(k, v) }
        root.put("lastPaths", lastObj)

        val titlesObj = JSONObject()
        serverTitles.forEach { (k, v) -> titlesObj.put(k, v) }
        root.put("serverTitles", titlesObj)

        val snapsArr = JSONArray()
        snapshots.forEach { (key, snap) ->
            val entriesArr = JSONArray()
            snap.entries.take(MAX_PERSISTED_ENTRIES_PER_DIR).forEach { e ->
                entriesArr.put(
                    JSONObject()
                        .put("n", e.name)
                        .put("p", e.path)
                        .put("d", e.isDirectory)
                        .put("s", e.sizeBytes)
                        .put("m", e.lastModifiedMs),
                )
            }
            snapsArr.put(
                JSONObject()
                    .put("sid", key.first)
                    .put("path", key.second)
                    .put("root", snap.rootPath)
                    .put("title", snap.serverTitle)
                    .put("entries", entriesArr),
            )
        }
        root.put("snapshots", snapsArr)
        return root.toString()
    }

    companion object {
        private const val TAG = "BrowseSnapshotCache"
        private const val MAX_SNAPSHOTS = 64
        private const val MAX_PERSISTED_ENTRIES_PER_DIR = 500
        private const val LOAD_FACTOR = 0.75f
    }
}

private data class ParsedBrowsePayload(
    val lastPaths: Map<String, String>,
    val serverTitles: Map<String, String>,
    val snapshots: List<Pair<Pair<String, String>, BrowseDirSnapshot>>,
)

private fun decodePayload(raw: String): ParsedBrowsePayload? = runCatching {
    val root = JSONObject(raw)
    val parsedLast = decodeStringMap(root.optJSONObject("lastPaths"))
    val parsedTitles = decodeStringMap(root.optJSONObject("serverTitles"))
    val parsedSnaps = ArrayList<Pair<Pair<String, String>, BrowseDirSnapshot>>()
    val arr = root.optJSONArray("snapshots")
    if (arr != null) {
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let(::decodeSnapshotItem)?.let(parsedSnaps::add)
        }
    }
    ParsedBrowsePayload(parsedLast, parsedTitles, parsedSnaps)
}.getOrNull()

private fun decodeStringMap(obj: JSONObject?): Map<String, String> {
    if (obj == null) return emptyMap()
    val out = HashMap<String, String>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        val v = obj.optString(k)
        if (v.isNotEmpty()) out[k] = v
    }
    return out
}

private fun decodeSnapshotItem(obj: JSONObject): Pair<Pair<String, String>, BrowseDirSnapshot>? {
    val sid = obj.optString("sid").takeIf { it.isNotEmpty() } ?: return null
    val path = obj.optString("path").takeIf { it.isNotEmpty() } ?: return null
    val rootPath = obj.optString("root").ifEmpty { ROOT_PATH }
    val title = obj.optString("title")
    val entriesArr = obj.optJSONArray("entries") ?: return null
    val entries = ArrayList<RemoteEntry>(entriesArr.length())
    for (i in 0 until entriesArr.length()) {
        entriesArr.optJSONObject(i)?.let(::decodeEntry)?.let(entries::add)
    }
    return (sid to path) to BrowseDirSnapshot(rootPath, title, entries)
}

private fun decodeEntry(e: JSONObject): RemoteEntry? {
    val name = e.optString("n").takeIf { it.isNotBlank() } ?: return null
    val ep = e.optString("p").takeIf { it.isNotBlank() } ?: return null
    return RemoteEntry(
        name = name,
        path = ep,
        isDirectory = e.optBoolean("d", false),
        sizeBytes = e.optLong("s", 0L),
        lastModifiedMs = e.optLong("m", 0L),
    )
}
