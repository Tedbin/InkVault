package com.inkvault.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton

internal val Context.remoteFolderBookmarksDataStore by preferencesDataStore(name = "remote_folder_bookmarks")

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class RemoteFolderBookmarksDataStore

/**
 * A remote SMB/FTP directory pinned as a quick-access shortcut on the Home screen (#50).
 */
data class PinnedRemoteFolder(
    val serverId: String,
    val path: String,
    val alias: String = "",
    val pinnedAtMs: Long = 0L,
) {
    /** Display label: user-defined alias if set, else the leaf directory name. */
    val effectiveLabel: String
        get() = alias.trim().ifEmpty { path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" } }
}

/**
 * A remote SMB/FTP directory starred inside the unified Favorites shelf (#51).
 */
data class FavoriteRemoteFolder(
    val serverId: String,
    val path: String,
    val displayName: String = "",
    val addedAtMs: Long = 0L,
) {
    val effectiveLabel: String
        get() = displayName.trim().ifEmpty { path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" } }
}

/**
 * Shared DataStore-backed persistence for pinned SMB shortcuts (#50) and favorited SMB folders
 * (#51). Lives in `:core:data` so both `:feature:remote` and `:feature:library` observe and mutate
 * the exact same source of truth without altering Room schema tables.
 */
@Singleton
class RemoteFolderBookmarksStore @Inject constructor(
    @RemoteFolderBookmarksDataStore private val store: DataStore<Preferences>,
) {
    fun observeAllPinned(): Flow<List<PinnedRemoteFolder>> =
        store.data.map { prefs -> decodePinned(prefs[KEY_PINNED]) }

    fun observePinnedForServer(serverId: String): Flow<Set<String>> =
        observeAllPinned().map { list ->
            list.filter { it.serverId == serverId }.map { it.path }.toSet()
        }

    suspend fun togglePinned(serverId: String, path: String, defaultAlias: String = ""): Boolean {
        val cleanPath = normalizePath(path) ?: return false
        var added = false
        store.edit { prefs ->
            val list = decodePinned(prefs[KEY_PINNED]).toMutableList()
            val idx = list.indexOfFirst { it.serverId == serverId && it.path == cleanPath }
            if (idx >= 0) {
                list.removeAt(idx)
                added = false
            } else {
                list.add(
                    PinnedRemoteFolder(
                        serverId = serverId,
                        path = cleanPath,
                        alias = defaultAlias.trim(),
                        pinnedAtMs = System.currentTimeMillis(),
                    ),
                )
                added = true
            }
            prefs[KEY_PINNED] = encodePinned(list)
        }
        return added
    }

    suspend fun unpin(serverId: String, path: String) {
        val cleanPath = normalizePath(path) ?: return
        store.edit { prefs ->
            val updated = decodePinned(prefs[KEY_PINNED])
                .filterNot { it.serverId == serverId && it.path == cleanPath }
            prefs[KEY_PINNED] = encodePinned(updated)
        }
    }

    suspend fun renamePinnedAlias(serverId: String, path: String, newAlias: String) {
        val cleanPath = normalizePath(path) ?: return
        store.edit { prefs ->
            val updated = decodePinned(prefs[KEY_PINNED]).map { item ->
                if (item.serverId == serverId && item.path == cleanPath) {
                    item.copy(alias = newAlias.trim())
                } else {
                    item
                }
            }
            prefs[KEY_PINNED] = encodePinned(updated)
        }
    }

    fun observeAllFavorites(): Flow<List<FavoriteRemoteFolder>> =
        store.data.map { prefs -> decodeFavorites(prefs[KEY_FAVORITES]) }

    fun observeFavoritesForServer(serverId: String): Flow<Set<String>> =
        observeAllFavorites().map { list ->
            list.filter { it.serverId == serverId }.map { it.path }.toSet()
        }

    suspend fun toggleFavorite(serverId: String, path: String, displayName: String = ""): Boolean {
        val cleanPath = normalizePath(path) ?: return false
        var added = false
        store.edit { prefs ->
            val list = decodeFavorites(prefs[KEY_FAVORITES]).toMutableList()
            val idx = list.indexOfFirst { it.serverId == serverId && it.path == cleanPath }
            if (idx >= 0) {
                list.removeAt(idx)
                added = false
            } else {
                list.add(
                    FavoriteRemoteFolder(
                        serverId = serverId,
                        path = cleanPath,
                        displayName = displayName.trim(),
                        addedAtMs = System.currentTimeMillis(),
                    ),
                )
                added = true
            }
            prefs[KEY_FAVORITES] = encodeFavorites(list)
        }
        return added
    }

    suspend fun removeFavorite(serverId: String, path: String) {
        val cleanPath = normalizePath(path) ?: return
        store.edit { prefs ->
            val updated = decodeFavorites(prefs[KEY_FAVORITES])
                .filterNot { it.serverId == serverId && it.path == cleanPath }
            prefs[KEY_FAVORITES] = encodeFavorites(updated)
        }
    }

    private companion object {
        val KEY_PINNED = stringPreferencesKey("pinned_remote_folders_json")
        val KEY_FAVORITES = stringPreferencesKey("favorite_remote_folders_json")
        const val MAX_PATH_LENGTH = 4096

        fun normalizePath(path: String): String? {
            if (!path.startsWith("/") || path.length > MAX_PATH_LENGTH) return null
            if (path.split('/').any { it == ".." }) return null
            return if (path == "/") "/" else path.trimEnd('/')
        }

        fun encodePinned(items: List<PinnedRemoteFolder>): String {
            val arr = JSONArray()
            items.forEach { item ->
                arr.put(
                    JSONObject()
                        .put("serverId", item.serverId)
                        .put("path", item.path)
                        .put("alias", item.alias)
                        .put("pinnedAtMs", item.pinnedAtMs),
                )
            }
            return arr.toString()
        }

        fun decodePinned(raw: String?): List<PinnedRemoteFolder> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { obj ->
                        val serverId = obj.optString("serverId").takeIf { it.isNotBlank() }
                        val path = normalizePath(obj.optString("path"))
                        if (serverId != null && path != null) {
                            PinnedRemoteFolder(
                                serverId = serverId,
                                path = path,
                                alias = obj.optString("alias", ""),
                                pinnedAtMs = obj.optLong("pinnedAtMs", 0L),
                            )
                        } else {
                            null
                        }
                    }
                }
            }.getOrDefault(emptyList())
        }

        fun encodeFavorites(items: List<FavoriteRemoteFolder>): String {
            val arr = JSONArray()
            items.forEach { item ->
                arr.put(
                    JSONObject()
                        .put("serverId", item.serverId)
                        .put("path", item.path)
                        .put("displayName", item.displayName)
                        .put("addedAtMs", item.addedAtMs),
                )
            }
            return arr.toString()
        }

        fun decodeFavorites(raw: String?): List<FavoriteRemoteFolder> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { obj ->
                        val serverId = obj.optString("serverId").takeIf { it.isNotBlank() }
                        val path = normalizePath(obj.optString("path"))
                        if (serverId != null && path != null) {
                            FavoriteRemoteFolder(
                                serverId = serverId,
                                path = path,
                                displayName = obj.optString("displayName", ""),
                                addedAtMs = obj.optLong("addedAtMs", 0L),
                            )
                        } else {
                            null
                        }
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}
