package com.absolutex.core.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Verifies the Room v9 -> v10 AutoMigration against the exported `9.json` and `10.json` schemas,
 * including default column values on `library_book` and `ON DELETE CASCADE` behavior for
 * `remote_server` -> `storage_location` and `remote_dir_snapshot`.
 *
 * Uses the same direct schema-seeding pattern as [LegacyUnreadMigrationTest] because
 * `core/data/build.gradle.kts` does not bundle `schemas/` into Robolectric unit-test assets
 * (required by `MigrationTestHelper` asset loading).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomV10MigrationTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun schemaFile(version: Int): File {
        val file = File("schemas/com.absolutex.core.data.AbsolutexDatabase/$version.json")
        assertTrue("exported schema $version missing: $file", file.isFile)
        return file
    }

    private fun seedV9(): File {
        val file = File(tmp.root, "v9-to-v10.db")
        val schema = JSONObject(schemaFile(9).readText()).getJSONObject("database")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val name = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", name))
                val indices = entity.optJSONArray("indices")
                for (j in 0 until (indices?.length() ?: 0)) {
                    db.execSQL(
                        indices!!.getJSONObject(j)
                            .getString("createSql")
                            .replace("\${TABLE_NAME}", name),
                    )
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))

            db.execSQL(
                "INSERT INTO reading_progress (bookId, pageIndex, pageCount, updatedAt) " +
                    "VALUES ('book:1', 12, 48, 1000)",
            )
            db.execSQL(
                "INSERT INTO library_book " +
                    "(path, contentKey, series, title, issue, issueRaw, volume, year, " +
                    "sizeBytes, lastModified, isImageFolder, pageCount, addedAt, seenAtScan, " +
                    "isFavorite, format, fileName) " +
                    "VALUES ('/comics/a.cbz', 'a:1024', 'Series A', 'Issue 1', 1.0, '1', 1, 2024, " +
                    "1024, 999, 0, 48, 500, 10, 1, 'cbz', 'a.cbz')",
            )
            db.execSQL(
                "INSERT INTO bookmark (bookId, pageIndex, createdAt) " +
                    "VALUES ('book:1', 7, 1001)",
            )
            db.execSQL("INSERT INTO book_prefs (bookId) VALUES ('book:1')")
            db.execSQL(
                "INSERT INTO page_view (bookKey, page, atEpochMs) VALUES ('book:1', 12, 1002)",
            )
            db.version = 9
        }
        return file
    }

    private fun openMigrated(file: File): AbsolutexDatabase =
        Room.databaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AbsolutexDatabase::class.java,
            file.path,
        )
            .addMigrations(LegacyUnreadMigration)
            .allowMainThreadQueries()
            .build()

    @Test fun `v9 to v10 migration preserves existing data and applies new column defaults`() = runTest {
        val v10Schema = JSONObject(schemaFile(10).readText()).getJSONObject("database")
        val expectedHash = v10Schema.getString("identityHash")
        val file = seedV9()
        val db = openMigrated(file)
        try {
            // Confirm Room upgraded to v10 and matches the exported 10.json identity hash.
            val openDb = db.openHelper.writableDatabase
            assertEquals(10, openDb.version)
            openDb.query("SELECT identity_hash FROM room_master_table LIMIT 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedHash, cursor.getString(0))
            }

            // reading_progress preserved losslessly.
            assertEquals(
                ReadingProgress(bookId = "book:1", pageIndex = 12, pageCount = 48, updatedAt = 1000L),
                db.progressDao().get("book:1"),
            )

            // library_book preserved losslessly with v10 defaults.
            val books = db.libraryDao().allOnce()
            assertEquals(1, books.size)
            val book = books.single()
            assertEquals("/comics/a.cbz", book.path)
            assertEquals("a:1024", book.contentKey)
            assertEquals("Series A", book.series)
            assertEquals("Issue 1", book.title)
            assertEquals(1024L, book.sizeBytes)
            assertEquals(48, book.pageCount)
            assertEquals(500L, book.addedAt)
            assertTrue(book.isFavorite)
            assertEquals("cbz", book.format)
            assertEquals("a.cbz", book.fileName)
            assertEquals("LOCAL", book.sourceType)
            assertNull(book.locationId)
            assertNull(book.serverId)
            assertNull(book.remotePath)
            assertEquals("NONE", book.offlineStatus)

            // bookmark preserved losslessly.
            val bookmarks = db.bookmarkDao().pages("book:1").first()
            assertEquals(listOf(7), bookmarks)

            // book_prefs and page_view preserved losslessly.
            assertEquals("book:1", db.bookPrefsDao().get("book:1")?.bookId)
            assertEquals(1, db.pageViewDao().count())
        } finally {
            db.close()
        }
    }

    @Test fun `deleting remote_server cascades to storage_location and remote_dir_snapshot`() = runTest {
        val db = openMigrated(seedV9())
        try {
            val serverDao = db.remoteServerDao()
            val locationDao = db.storageLocationDao()
            val snapshotDao = db.remoteDirSnapshotDao()

            serverDao.upsert(
                RemoteServerEntity(
                    id = "nas-1",
                    kind = "SMB",
                    label = "Home NAS",
                    host = "192.168.1.10",
                    port = 445,
                    share = "comics",
                    rootPath = "/",
                    username = "reader",
                    isGuest = false,
                    securityMode = "ENCRYPTED_SMB3",
                    createdAt = 100L,
                ),
            )
            serverDao.upsert(
                RemoteServerEntity(
                    id = "nas-2",
                    kind = "SMB",
                    label = "Backup NAS",
                    host = "192.168.1.20",
                    port = 445,
                    share = "archive",
                    rootPath = "/",
                    isGuest = true,
                    createdAt = 200L,
                ),
            )
            locationDao.upsertAll(
                listOf(
                    StorageLocationEntity(
                        id = "loc-local",
                        sourceType = "SAF",
                        uriOrPath = "content://com.android.externalstorage/tree/primary%3AComics",
                        serverId = null,
                    ),
                    StorageLocationEntity(
                        id = "loc-nas-1",
                        sourceType = "SMB_MOUNT",
                        uriOrPath = "absolutex-remote://nas-1/manga",
                        serverId = "nas-1",
                        remoteShare = "comics",
                        remotePath = "/manga",
                    ),
                    StorageLocationEntity(
                        id = "loc-nas-2",
                        sourceType = "SMB_MOUNT",
                        uriOrPath = "absolutex-remote://nas-2/books",
                        serverId = "nas-2",
                        remoteShare = "archive",
                        remotePath = "/books",
                    ),
                ),
            )
            snapshotDao.upsert(
                RemoteDirSnapshotEntity(
                    serverId = "nas-1",
                    path = "/manga",
                    lastModifiedMs = 1234L,
                    entryCount = 2,
                    entriesJson = "[]",
                    syncedAtMs = 5678L,
                ),
            )
            snapshotDao.upsert(
                RemoteDirSnapshotEntity(
                    serverId = "nas-2",
                    path = "/books",
                    lastModifiedMs = 1234L,
                    entryCount = 1,
                    entriesJson = "[]",
                    syncedAtMs = 5678L,
                ),
            )

            assertEquals(1, serverDao.delete("nas-1"))

            // Dependent rows for nas-1 are automatically deleted by ON DELETE CASCADE.
            assertEquals(listOf("loc-local", "loc-nas-2"), locationDao.allOnce().map { it.id })
            assertTrue(snapshotDao.allForServer("nas-1").isEmpty())
            assertEquals(1, snapshotDao.allForServer("nas-2").size)
        } finally {
            db.close()
        }
    }
}
