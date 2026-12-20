package com.inkvault.remote.sync

import com.inkvault.core.data.InkVaultDatabase
import com.inkvault.core.data.RemoteServerDao
import com.inkvault.core.data.RemoteServerEntity
import com.inkvault.core.data.StorageDataMigrator
import com.inkvault.core.data.StorageMigrationResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room v10 backed store for non-secret [RemoteServer] metadata.
 *
 * Security invariant: passwords and API keys NEVER enter Room — they remain exclusively in
 * Android Keystore (`SyncSecrets`). Deleting a server row cascades to `storage_location` and
 * `remote_dir_snapshot` via foreign keys defined on Room v10 entities.
 */
class RoomRemoteServerStore(
    private val dao: RemoteServerDao,
) {
    val servers: Flow<List<RemoteServer>> = dao.observeAll().map { entities ->
        entities.mapNotNull { it.toRemoteServer() }
    }

    suspend fun current(): List<RemoteServer> =
        dao.allOnce().mapNotNull { it.toRemoteServer() }

    suspend fun get(id: String): RemoteServer? =
        dao.get(id)?.toRemoteServer()

    suspend fun save(server: RemoteServer, createdAt: Long = 0L) {
        val error = validateRemoteServer(server)
        if (error != null) throw IllegalArgumentException(error)
        val existing = dao.get(server.id)
        val normalised = normaliseRemoteServer(server)
        dao.upsert(
            normalised.toEntity(
                createdAt = existing?.createdAt ?: createdAt,
                label = existing?.label.orEmpty(),
            ),
        )
    }

    suspend fun remove(id: String): Boolean = dao.delete(id) > 0

    /**
     * One-time idempotent migration from legacy DataStore [RemoteServers] (and optional local
     * [locations] from `appPrefs.locations`) into Room v10 in a single transaction.
     *
     * Never reads or migrates passwords or API tokens.
     */
    suspend fun migrateFromDataStore(
        legacy: RemoteServers,
        database: InkVaultDatabase,
        locations: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
    ): StorageMigrationResult {
        val legacyEntities = legacy.current().map { server ->
            normaliseRemoteServer(server).toEntity(createdAt = nowMs)
        }
        return StorageDataMigrator(database).migrate(
            locations = locations,
            servers = legacyEntities,
            nowMs = nowMs,
        )
    }

    companion object {
        const val SECURITY_MODE_ENCRYPTED_SMB3 = "ENCRYPTED_SMB3"
        const val SECURITY_MODE_COMPAT_UNSIGNED = "COMPAT_UNSIGNED"
    }
}

/**
 * Converts a domain [RemoteServer] to its non-secret Room v10 [RemoteServerEntity].
 */
fun RemoteServer.toEntity(
    label: String = this.label,
    createdAt: Long = 0L,
): RemoteServerEntity = when (this) {
    is SmbServer -> RemoteServerEntity(
        id = id,
        kind = RemoteKind.SMB.name,
        label = label,
        host = host,
        port = port,
        share = share,
        rootPath = path.ifBlank { "/" },
        username = username,
        isGuest = isGuest,
        securityMode = if (allowUnsigned) {
            RoomRemoteServerStore.SECURITY_MODE_COMPAT_UNSIGNED
        } else {
            RoomRemoteServerStore.SECURITY_MODE_ENCRYPTED_SMB3
        },
        createdAt = createdAt,
    )

    is FtpServer -> RemoteServerEntity(
        id = id,
        kind = RemoteKind.FTP.name,
        label = label,
        host = host,
        port = port,
        rootPath = path,
        username = username,
        useTls = useTls,
        allowCleartext = allowCleartext,
        createdAt = createdAt,
    )

    is KomgaServer -> RemoteServerEntity(
        id = id,
        kind = RemoteKind.KOMGA.name,
        label = label,
        baseUrl = baseUrl,
        allowCleartext = allowCleartext,
        username = username.orEmpty(),
        usesApiKey = usesApiKey,
        createdAt = createdAt,
    )

    is KavitaServer -> RemoteServerEntity(
        id = id,
        kind = RemoteKind.KAVITA.name,
        label = label,
        baseUrl = baseUrl,
        allowCleartext = allowCleartext,
        username = username.orEmpty(),
        usesApiKey = usesApiKey,
        createdAt = createdAt,
    )

    is WebDavServer -> httpServerEntity(
        id, RemoteKind.WEBDAV, label, baseUrl, allowCleartext, username, false, createdAt,
    )
    is OpdsServer -> httpServerEntity(
        id, RemoteKind.OPDS, label, baseUrl, allowCleartext, username, false, createdAt,
    )
}

/**
 * Converts a Room v10 [RemoteServerEntity] back to its domain [RemoteServer], returning null
 * for unknown kinds (forward compatibility).
 */
fun RemoteServerEntity.toRemoteServer(): RemoteServer? = when (kind) {
    RemoteKind.SMB.name -> {
        if (host.isBlank() || (!isGuest && username.isBlank())) return null
        SmbServer(
            id = id,
            host = host,
            share = share,
            path = rootPath.ifBlank { "/" },
            port = if (port > 0) port else SmbServer.DEFAULT_PORT,
            username = username,
            allowUnsigned = securityMode != RoomRemoteServerStore.SECURITY_MODE_ENCRYPTED_SMB3,
            isGuest = isGuest,
            label = label,
        )
    }

    RemoteKind.FTP.name -> {
        if (host.isBlank() || rootPath.isBlank() || username.isBlank()) return null
        FtpServer(
            id = id,
            host = host,
            port = if (port > 0) port else FtpServer.DEFAULT_PORT,
            path = rootPath,
            username = username,
            useTls = useTls,
            allowCleartext = allowCleartext,
            label = label,
        )
    }

    RemoteKind.KOMGA.name -> {
        if (baseUrl.isBlank()) return null
        KomgaServer(
            id = id,
            baseUrl = baseUrl,
            allowCleartext = allowCleartext,
            username = username.ifBlank { null },
            usesApiKey = usesApiKey,
            label = label,
        )
    }

    RemoteKind.KAVITA.name -> {
        if (baseUrl.isBlank()) return null
        KavitaServer(
            id = id,
            baseUrl = baseUrl,
            allowCleartext = allowCleartext,
            username = username.ifBlank { null },
            usesApiKey = usesApiKey,
            label = label,
        )
    }

    RemoteKind.WEBDAV.name -> baseUrl.takeIf { it.isNotBlank() }?.let {
        WebDavServer(id, it, allowCleartext, username.ifBlank { null }, label)
    }
    RemoteKind.OPDS.name -> baseUrl.takeIf { it.isNotBlank() }?.let {
        OpdsServer(id, it, allowCleartext, username.ifBlank { null }, label)
    }

    else -> null
}

private fun validateRemoteServer(server: RemoteServer): String? = when (server) {
    is SmbServer -> validateSmb(server)
    is FtpServer -> validateFtp(server)
    is WebDavServer -> validateServerUrl(server.baseUrl, server.allowCleartext)
    is OpdsServer -> validateServerUrl(server.baseUrl, server.allowCleartext)
    is KomgaServer -> validateServerUrl(server.baseUrl, server.allowCleartext)
    is KavitaServer -> validateServerUrl(server.baseUrl, server.allowCleartext)
}

private fun normaliseRemoteServer(server: RemoteServer): RemoteServer = when (server) {
    is SmbServer -> server.copy(
        host = server.host.trim(),
        share = server.share.trim(),
        path = normalisePath(server.path).ifBlank { "/" },
        username = server.username.trim(),
    )

    is FtpServer -> server.copy(
        host = server.host.trim(),
        path = normalisePath(server.path),
        username = server.username.trim(),
    )

    is WebDavServer -> server.copy(baseUrl = server.baseUrl.trim().trimEnd('/'))
    is OpdsServer -> server.copy(baseUrl = server.baseUrl.trim().trimEnd('/'))
    is KomgaServer -> server.copy(baseUrl = server.baseUrl.trim().trimEnd('/'))
    is KavitaServer -> server.copy(baseUrl = server.baseUrl.trim().trimEnd('/'))
}

private fun httpServerEntity(
    id: String,
    kind: RemoteKind,
    label: String,
    baseUrl: String,
    allowCleartext: Boolean,
    username: String?,
    usesApiKey: Boolean,
    createdAt: Long,
): RemoteServerEntity = RemoteServerEntity(
    id = id,
    kind = kind.name,
    label = label,
    baseUrl = baseUrl,
    allowCleartext = allowCleartext,
    username = username.orEmpty(),
    usesApiKey = usesApiKey,
    createdAt = createdAt,
)
