package com.absolutex.core.data

import androidx.room.withTransaction
import java.security.MessageDigest

/**
 * Summary of rows inserted by [StorageDataMigrator.migrate].
 */
data class StorageMigrationResult(
    val locationsAdded: Int,
    val serversAdded: Int,
)

/**
 * Idempotent, single-transaction migrator from legacy DataStore settings (`appPrefs.locations`
 * and non-secret `remote_servers` metadata) into Room v10 (`storage_location` and
 * `remote_server`).
 *
 * Security invariant: passwords and API tokens are NEVER accepted or stored here — they stay
 * exclusively in Android Keystore (`SyncSecrets`).
 */
class StorageDataMigrator(
    private val database: AbsolutexDatabase,
) {
    /**
     * Migrates legacy [locations] (`SAF` / `FILE` URIs or paths) and non-secret [servers] into
     * Room inside one transaction.
     *
     * Idempotent: running this multiple times skips any `uriOrPath` already present in
     * `storage_location` and any `id` already present in `remote_server`, so it never creates
     * duplicate rows or overwrites user edits made after the first migration.
     */
    suspend fun migrate(
        locations: Set<String> = emptySet(),
        servers: List<RemoteServerEntity> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
    ): StorageMigrationResult {
        if (locations.isEmpty() && servers.isEmpty()) {
            return StorageMigrationResult(locationsAdded = 0, serversAdded = 0)
        }
        return database.withTransaction {
            val serverDao = database.remoteServerDao()
            val locationDao = database.storageLocationDao()

            val existingServerIds = serverDao.allOnce().mapTo(HashSet()) { it.id }
            val newServers = servers
                .filter { it.id.isNotBlank() }
                .distinctBy { it.id }
                .filterNot { it.id in existingServerIds }
            if (newServers.isNotEmpty()) {
                serverDao.upsertAll(newServers)
            }

            val existingUris = locationDao.allOnce().mapTo(HashSet()) { it.uriOrPath }
            val newLocations = locations
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .filterNot { it in existingUris }
                .map { uriOrPath ->
                    StorageLocationEntity(
                        id = locationIdFor(uriOrPath),
                        sourceType = sourceTypeFor(uriOrPath),
                        uriOrPath = uriOrPath,
                        label = labelFor(uriOrPath),
                        enabled = true,
                        createdAt = nowMs,
                    )
                }
            if (newLocations.isNotEmpty()) {
                locationDao.upsertAll(newLocations)
            }

            StorageMigrationResult(
                locationsAdded = newLocations.size,
                serversAdded = newServers.size,
            )
        }
    }

    companion object {
        const val SOURCE_TYPE_SAF = "SAF"
        const val SOURCE_TYPE_FILE = "FILE"
        const val SOURCE_TYPE_SMB_MOUNT = "SMB_MOUNT"

        fun sourceTypeFor(uriOrPath: String): String =
            if (uriOrPath.startsWith("content://", ignoreCase = true)) SOURCE_TYPE_SAF else SOURCE_TYPE_FILE

        /** Deterministic ID derived from [uriOrPath] so repeated migrations never diverge. */
        fun locationIdFor(uriOrPath: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(uriOrPath.toByteArray(Charsets.UTF_8))
            val hex = buildString(16) {
                for (i in 0 until 8) {
                    append(((digest[i].toInt() and 0xFF) or 0x100).toString(16).substring(1))
                }
            }
            return "loc-$hex"
        }

        private fun labelFor(uriOrPath: String): String {
            val trimmed = uriOrPath.trimEnd('/', '\\')
            return trimmed.substringAfterLast('/').substringAfterLast('\\').ifBlank { uriOrPath }
        }
    }
}
