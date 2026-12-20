package com.absolutex.remote.sync

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.absolutex.core.data.AbsolutexDatabase
import com.absolutex.core.data.StorageLocationEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomRemoteServerStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun newDb(): AbsolutexDatabase =
        Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AbsolutexDatabase::class.java,
        ).allowMainThreadQueries().build()

    private fun TestScope.newDataStore(name: String) =
        PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "$name.preferences_pb") },
        )

    @Test fun `bidirectional mapping preserves SMB FTP Komga and Kavita fields including guest and unsigned`() = runTest {
        val db = newDb()
        try {
            val store = RoomRemoteServerStore(db.remoteServerDao())
            val servers = listOf(
                SmbServer(
                    id = "smb-enc",
                    host = "nas.local",
                    share = "comics",
                    path = "/manga",
                    port = 445,
                    username = "alice",
                    allowUnsigned = false,
                    isGuest = false,
                ),
                SmbServer(
                    id = "smb-guest",
                    host = "192.168.1.5",
                    share = "public",
                    path = "/",
                    port = 4450,
                    username = "",
                    allowUnsigned = true,
                    isGuest = true,
                ),
                FtpServer(
                    id = "ftp-1",
                    host = "ftp.example.com",
                    port = 2121,
                    path = "/books",
                    username = "bob",
                    useTls = true,
                    allowCleartext = false,
                ),
                KomgaServer(
                    id = "komga-1",
                    baseUrl = "https://komga.example.com",
                    allowCleartext = false,
                    username = "reader",
                    usesApiKey = true,
                ),
                KavitaServer(
                    id = "kavita-1",
                    baseUrl = "http://192.168.1.8:5000",
                    allowCleartext = true,
                    username = null,
                    usesApiKey = true,
                ),
            )

            servers.forEachIndexed { idx, s -> store.save(s, createdAt = idx.toLong()) }

            assertEquals(servers, store.current())
            assertEquals(servers, store.servers.first())
            assertEquals(
                RoomRemoteServerStore.SECURITY_MODE_ENCRYPTED_SMB3,
                db.remoteServerDao().get("smb-enc")?.securityMode,
            )
            assertEquals(
                RoomRemoteServerStore.SECURITY_MODE_COMPAT_UNSIGNED,
                db.remoteServerDao().get("smb-guest")?.securityMode,
            )
            assertTrue(store.remove("smb-guest"))
            assertNull(store.get("smb-guest"))
            assertFalse(store.remove("smb-guest"))
        } finally {
            db.close()
        }
    }

    @Test fun `idempotent migration from DataStore copies metadata without duplicates`() = runTest {
        val db = newDb()
        try {
            val legacy = RemoteServers(newDataStore("remote_servers"))
            val smb = SmbServer(
                id = "smb-1",
                host = "nas.local",
                share = "comics",
                path = "/a",
                username = "alice",
                allowUnsigned = true,
                isGuest = false,
            )
            val komga = KomgaServer(
                id = "komga-1",
                baseUrl = "https://komga.local",
                username = "alice",
                usesApiKey = true,
            )
            legacy.save(smb)
            legacy.save(komga)

            val store = RoomRemoteServerStore(db.remoteServerDao())
            val locations = setOf(
                "content://tree/primary%3AComics",
                "/sdcard/Comics",
            )

            val first = store.migrateFromDataStore(legacy, db, locations = locations, nowMs = 100L)
            assertEquals(2, first.serversAdded)
            assertEquals(2, first.locationsAdded)
            assertEquals(listOf(komga, smb), store.current())
            assertEquals(2, db.storageLocationDao().allOnce().size)

            // Re-running produces zero duplicates and preserves existing data.
            val second = store.migrateFromDataStore(legacy, db, locations = locations, nowMs = 200L)
            assertEquals(0, second.serversAdded)
            assertEquals(0, second.locationsAdded)
            assertEquals(listOf(komga, smb), store.current())
            assertEquals(2, db.storageLocationDao().allOnce().size)
        } finally {
            db.close()
        }
    }

    @Test fun `removing server cascades mounted storage locations`() = runTest {
        val db = newDb()
        try {
            val store = RoomRemoteServerStore(db.remoteServerDao())
            store.save(
                SmbServer(
                    id = "nas-1",
                    host = "nas.local",
                    share = "comics",
                    path = "/",
                    username = "",
                    isGuest = true,
                ),
            )
            db.storageLocationDao().upsert(
                StorageLocationEntity(
                    id = "mount-1",
                    sourceType = "SMB_MOUNT",
                    uriOrPath = "absolutex-remote://nas-1/comics",
                    serverId = "nas-1",
                    remoteShare = "comics",
                    remotePath = "/",
                ),
            )

            assertTrue(store.remove("nas-1"))
            assertTrue(db.storageLocationDao().allOnce().isEmpty())
        } finally {
            db.close()
        }
    }
}
