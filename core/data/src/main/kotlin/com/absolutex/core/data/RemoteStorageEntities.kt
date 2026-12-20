package com.absolutex.core.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Non-secret persisted remote server metadata (SMB / FTP / Komga / Kavita).
 * Passwords and API keys NEVER live in Room — they remain exclusively in Android Keystore
 * (`SyncSecrets`).
 */
@Entity(tableName = "remote_server")
data class RemoteServerEntity(
    @PrimaryKey val id: String,
    val kind: String,
    @ColumnInfo(defaultValue = "''") val label: String = "",
    @ColumnInfo(defaultValue = "''") val host: String = "",
    @ColumnInfo(defaultValue = "0") val port: Int = 0,
    @ColumnInfo(defaultValue = "''") val share: String = "",
    @ColumnInfo(defaultValue = "'/'") val rootPath: String = "/",
    @ColumnInfo(defaultValue = "''") val username: String = "",
    @ColumnInfo(defaultValue = "0") val isGuest: Boolean = false,
    @ColumnInfo(defaultValue = "'ENCRYPTED_SMB3'") val securityMode: String = "ENCRYPTED_SMB3",
    @ColumnInfo(defaultValue = "0") val useTls: Boolean = false,
    @ColumnInfo(defaultValue = "0") val allowCleartext: Boolean = false,
    @ColumnInfo(defaultValue = "''") val baseUrl: String = "",
    @ColumnInfo(defaultValue = "0") val usesApiKey: Boolean = false,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0L,
)

/** Unified library storage location: local SAF / FILE folder or mounted SMB share subpath. */
@Entity(
    tableName = "storage_location",
    foreignKeys = [
        ForeignKey(
            entity = RemoteServerEntity::class,
            parentColumns = ["id"],
            childColumns = ["serverId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("serverId"),
        Index(value = ["uriOrPath"], unique = true),
    ],
)
data class StorageLocationEntity(
    @PrimaryKey val id: String,
    /** `SAF`, `FILE`, or `SMB_MOUNT`. */
    val sourceType: String,
    val uriOrPath: String,
    val serverId: String? = null,
    val remoteShare: String? = null,
    val remotePath: String? = null,
    @ColumnInfo(defaultValue = "''") val label: String = "",
    @ColumnInfo(defaultValue = "1") val enabled: Boolean = true,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0L,
)

/** Cached directory listing snapshot for stale-while-revalidate browse & incremental SMB scans. */
@Entity(
    tableName = "remote_dir_snapshot",
    primaryKeys = ["serverId", "path"],
    foreignKeys = [
        ForeignKey(
            entity = RemoteServerEntity::class,
            parentColumns = ["id"],
            childColumns = ["serverId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("serverId")],
)
data class RemoteDirSnapshotEntity(
    val serverId: String,
    val path: String,
    val lastModifiedMs: Long,
    val entryCount: Int,
    val entriesJson: String,
    val syncedAtMs: Long,
)

/** Local offline copy metadata keyed by canonical logical `bookPath` (`absolutex-remote://...`). */
@Entity(
    tableName = "offline_copy",
    indices = [Index("serverId")],
)
data class OfflineCopyEntity(
    @PrimaryKey val bookPath: String,
    val serverId: String,
    val localPath: String,
    val expectedSizeBytes: Long,
    val downloadedBytes: Long,
    val remoteMtimeMs: Long,
    /** `NONE`, `DOWNLOADING`, `READY`, or `FAILED`. */
    val state: String,
    val updatedAtMs: Long,
)

@Dao
interface RemoteServerDao {
    @Query("SELECT * FROM remote_server ORDER BY createdAt ASC, id ASC")
    fun observeAll(): Flow<List<RemoteServerEntity>>

    @Query("SELECT * FROM remote_server ORDER BY createdAt ASC, id ASC")
    suspend fun allOnce(): List<RemoteServerEntity>

    @Query("SELECT * FROM remote_server WHERE id = :id")
    suspend fun get(id: String): RemoteServerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(server: RemoteServerEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(servers: List<RemoteServerEntity>)

    @Query("DELETE FROM remote_server WHERE id = :id")
    suspend fun delete(id: String): Int
}

@Dao
interface StorageLocationDao {
    @Query("SELECT * FROM storage_location ORDER BY createdAt ASC, id ASC")
    fun observeAll(): Flow<List<StorageLocationEntity>>

    @Query("SELECT * FROM storage_location ORDER BY createdAt ASC, id ASC")
    suspend fun allOnce(): List<StorageLocationEntity>

    @Query("SELECT * FROM storage_location WHERE sourceType = :sourceType ORDER BY createdAt ASC")
    suspend fun bySourceType(sourceType: String): List<StorageLocationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(location: StorageLocationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(locations: List<StorageLocationEntity>)

    @Query("DELETE FROM storage_location WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("DELETE FROM storage_location WHERE uriOrPath = :uriOrPath")
    suspend fun deleteByUri(uriOrPath: String): Int
}

@Dao
interface RemoteDirSnapshotDao {
    @Query("SELECT * FROM remote_dir_snapshot WHERE serverId = :serverId AND path = :path")
    suspend fun get(serverId: String, path: String): RemoteDirSnapshotEntity?

    @Query("SELECT * FROM remote_dir_snapshot WHERE serverId = :serverId")
    suspend fun allForServer(serverId: String): List<RemoteDirSnapshotEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(snapshot: RemoteDirSnapshotEntity)

    @Query("DELETE FROM remote_dir_snapshot WHERE serverId = :serverId AND path = :path")
    suspend fun delete(serverId: String, path: String): Int
}

@Dao
interface OfflineCopyDao {
    @Query("SELECT * FROM offline_copy WHERE bookPath = :bookPath")
    suspend fun get(bookPath: String): OfflineCopyEntity?

    @Query("SELECT * FROM offline_copy WHERE bookPath = :bookPath")
    fun observe(bookPath: String): Flow<OfflineCopyEntity?>

    @Query("SELECT * FROM offline_copy ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<OfflineCopyEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(copy: OfflineCopyEntity)

    @Query("DELETE FROM offline_copy WHERE bookPath = :bookPath")
    suspend fun delete(bookPath: String): Int
}
