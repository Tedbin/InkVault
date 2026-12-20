package com.inkvault.remote.sync

import org.json.JSONArray
import org.json.JSONObject

/** One book's portable reading state for WebDAV/SMB JSON sync. */
data class SyncBookState(
    val bookKey: String,
    val pageIndex: Int,
    val pageCount: Int,
    val updatedAtMs: Long,
    val isFavourite: Boolean = false,
    val bookmarks: List<Int> = emptyList(),
)

/** Top-level JSON snapshot exchanged over WebDAV or SMB shared folders. */
data class ProgressSyncSnapshot(
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAtMs: Long,
    val deviceId: String,
    val books: List<SyncBookState>,
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

/**
 * Pure JSON codec and conflict-free last-write-wins merger for cross-device reading progress,
 * bookmarks, and favourites synced via WebDAV or an SMB share.
 */
object WebDavProgressSync {

    /** Serialises [snapshot] to compact UTF-8 JSON. */
    fun encode(snapshot: ProgressSyncSnapshot): String {
        val booksArr = JSONArray()
        for (book in snapshot.books) {
            val bmArr = JSONArray()
            book.bookmarks.distinct().sorted().forEach { bmArr.put(it) }
            booksArr.put(
                JSONObject()
                    .put("bookKey", book.bookKey)
                    .put("pageIndex", book.pageIndex)
                    .put("pageCount", book.pageCount)
                    .put("updatedAtMs", book.updatedAtMs)
                    .put("isFavourite", book.isFavourite)
                    .put("bookmarks", bmArr),
            )
        }
        return JSONObject()
            .put("schemaVersion", snapshot.schemaVersion)
            .put("exportedAtMs", snapshot.exportedAtMs)
            .put("deviceId", snapshot.deviceId)
            .put("books", booksArr)
            .toString()
    }

    /** Decodes a JSON payload into [ProgressSyncSnapshot], or returns null if malformed. */
    fun decode(json: String): ProgressSyncSnapshot? {
        if (json.isBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            val version = root.optInt("schemaVersion", ProgressSyncSnapshot.SCHEMA_VERSION)
            val exportedAt = root.optLong("exportedAtMs", 0L)
            val deviceId = root.optString("deviceId", "")
            val booksArr = root.optJSONArray("books") ?: JSONArray()
            val books = (0 until booksArr.length()).mapNotNull { i ->
                booksArr.optJSONObject(i)?.let(::decodeBookState)
            }
            ProgressSyncSnapshot(
                schemaVersion = version,
                exportedAtMs = exportedAt,
                deviceId = deviceId,
                books = books,
            )
        }.getOrNull()
    }

    /**
     * Merges [local] and [remote] book states using last-write-wins for `pageIndex` and
     * `isFavourite`, and set-union for `bookmarks` so bookmarks from two devices never vanish.
     */
    fun merge(
        local: List<SyncBookState>,
        remote: List<SyncBookState>,
    ): List<SyncBookState> {
        val merged = LinkedHashMap<String, SyncBookState>(local.size + remote.size)
        for (item in local) {
            merged[item.bookKey] = item
        }
        for (rem in remote) {
            val existing = merged[rem.bookKey]
            if (existing == null) {
                merged[rem.bookKey] = rem
            } else {
                val winner = if (rem.updatedAtMs > existing.updatedAtMs) rem else existing
                val unionBookmarks = (existing.bookmarks + rem.bookmarks).distinct().sorted()
                val bestPageCount = maxOf(existing.pageCount, rem.pageCount)
                merged[rem.bookKey] = winner.copy(
                    pageCount = bestPageCount,
                    bookmarks = unionBookmarks,
                )
            }
        }
        return merged.values.toList()
    }
}

private fun decodeBookState(obj: JSONObject): SyncBookState? {
    val key = obj.optString("bookKey", "").trim()
    if (key.isEmpty()) return null
    val bmArr = obj.optJSONArray("bookmarks")
    val bookmarks = if (bmArr != null) {
        (0 until bmArr.length()).mapNotNull { idx ->
            bmArr.optInt(idx, -1).takeIf { it >= 0 }
        }.distinct().sorted()
    } else {
        emptyList()
    }
    return SyncBookState(
        bookKey = key,
        pageIndex = obj.optInt("pageIndex", 0).coerceAtLeast(0),
        pageCount = obj.optInt("pageCount", 0).coerceAtLeast(0),
        updatedAtMs = obj.optLong("updatedAtMs", 0L),
        isFavourite = obj.optBoolean("isFavourite", false),
        bookmarks = bookmarks,
    )
}
