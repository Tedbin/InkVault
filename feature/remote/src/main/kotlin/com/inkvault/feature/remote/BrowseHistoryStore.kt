package com.inkvault.feature.remote

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

internal val Context.browseHistoryFile by preferencesDataStore(name = "remote_browse")

/**
 * Last folder, pinned quick-jump folders, and mounted library scan paths per server (#36).
 */
@Singleton
class BrowseHistoryStore @Inject constructor(
    private val store: DataStore<Preferences>,
) {

    suspend fun lastDir(serverId: String): String? {
        val raw = store.data.map { it[keyFor(serverId)] }.first()
        return if (raw != null && isBrowsablePath(raw)) raw else null
    }

    suspend fun saveDir(serverId: String, path: String) {
        if (!isBrowsablePath(path)) return
        store.edit { it[keyFor(serverId)] = path }
    }

    fun observePinnedDirs(serverId: String): Flow<Set<String>> =
        store.data.map { prefs -> prefs[pinnedKeyFor(serverId)].orEmpty().filter(::isBrowsablePath).toSet() }

    suspend fun togglePinnedDir(serverId: String, path: String): Boolean {
        if (!isBrowsablePath(path)) return false
        var added = false
        store.edit { prefs ->
            val current = prefs[pinnedKeyFor(serverId)].orEmpty()
            if (path in current) {
                prefs[pinnedKeyFor(serverId)] = current - path
                added = false
            } else {
                prefs[pinnedKeyFor(serverId)] = current + path
                added = true
            }
        }
        return added
    }

    fun observeMountedDirs(serverId: String): Flow<Set<String>> =
        store.data.map { prefs -> prefs[mountedKeyFor(serverId)].orEmpty().filter(::isBrowsablePath).toSet() }

    suspend fun toggleMountedDir(serverId: String, path: String): Boolean {
        if (!isBrowsablePath(path)) return false
        var mounted = false
        store.edit { prefs ->
            val current = prefs[mountedKeyFor(serverId)].orEmpty()
            if (path in current) {
                prefs[mountedKeyFor(serverId)] = current - path
                mounted = false
            } else {
                prefs[mountedKeyFor(serverId)] = current + path
                mounted = true
            }
        }
        return mounted
    }

    private fun keyFor(serverId: String) = stringPreferencesKey(KEY_PREFIX + serverId)
    private fun pinnedKeyFor(serverId: String) = stringSetPreferencesKey(PINNED_PREFIX + serverId)
    private fun mountedKeyFor(serverId: String) = stringSetPreferencesKey(MOUNTED_PREFIX + serverId)

    private companion object {
        const val KEY_PREFIX = "last_dir_"
        const val PINNED_PREFIX = "pinned_dirs_"
        const val MOUNTED_PREFIX = "mounted_dirs_"
        const val MAX_PATH_LENGTH = 4096

        fun isBrowsablePath(path: String): Boolean {
            if (!path.startsWith("/")) return false
            if (path.length > MAX_PATH_LENGTH) return false
            return path.split('/').none { it == ".." }
        }
    }
}
