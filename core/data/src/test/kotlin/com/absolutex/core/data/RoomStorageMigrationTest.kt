package com.absolutex.core.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomStorageMigrationTest {

    private fun newDb(): AbsolutexDatabase =
        Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AbsolutexDatabase::class.java,
        ).allowMainThreadQueries().build()

    @Test fun `migrating locations and servers twice is idempotent and preserves existing edits`() = runTest {
        val db = newDb()
        try {
            val migrator = StorageDataMigrator(db)
            val locations = setOf(
                "content://com.android.externalstorage/tree/primary%3AComics",
                "/storage/emulated/0/Manga",
                "   ",
            )
            val servers = listOf(
                RemoteServerEntity(
                    id = "smb-1",
                    kind = "SMB",
                    label = "NAS",
                    host = "nas.local",
                    port = 445,
                    share = "comics",
                    rootPath = "/jp",
                    username = "reader",
                    isGuest = false,
                    securityMode = "ENCRYPTED_SMB3",
                    createdAt = 100L,
                ),
            )

            val first = migrator.migrate(locations = locations, servers = servers, nowMs = 1000L)
            assertEquals(StorageMigrationResult(locationsAdded = 2, serversAdded = 1), first)

            val storedLocations = db.storageLocationDao().allOnce().associateBy { it.sourceType }
            assertEquals(2, storedLocations.size)
            assertEquals(
                "content://com.android.externalstorage/tree/primary%3AComics",
                storedLocations["SAF"]?.uriOrPath,
            )
            assertEquals("/storage/emulated/0/Manga", storedLocations["FILE"]?.uriOrPath)

            // Simulate user editing the migrated server label after the first migration.
            val edited = db.remoteServerDao().get("smb-1")!!.copy(label = "Renamed NAS")
            db.remoteServerDao().upsert(edited)

            // Re-running migration adds nothing and does not overwrite existing rows.
            val second = migrator.migrate(locations = locations, servers = servers, nowMs = 2000L)
            assertEquals(StorageMigrationResult(locationsAdded = 0, serversAdded = 0), second)
            assertEquals(2, db.storageLocationDao().allOnce().size)
            assertEquals(1, db.remoteServerDao().allOnce().size)
            assertEquals("Renamed NAS", db.remoteServerDao().get("smb-1")?.label)
        } finally {
            db.close()
        }
    }
}
