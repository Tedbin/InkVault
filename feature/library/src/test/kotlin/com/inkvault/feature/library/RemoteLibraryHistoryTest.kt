package com.inkvault.feature.library

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.inkvault.core.data.InkVaultDatabase
import com.inkvault.core.data.LibraryReading
import com.inkvault.core.data.LibraryRepository
import com.inkvault.core.data.OpenedBooks
import com.inkvault.core.data.ReadingProgress
import com.inkvault.core.data.RemoteServerEntity
import com.inkvault.core.data.settings.AppPrefs
import com.inkvault.core.data.settings.AppPrefsSource
import com.inkvault.model.BookIdentity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression tests for Issue #19:
 * - Opening an SMB book (including `.zip` when `openGenericArchives == false`) records a
 *   `library_book` row with `sourceType = "SMB"` and appears in Recent & Comics.
 * - An SMB-only user with zero local folders does NOT get trapped on `NO_LOCATIONS`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteLibraryHistoryTest {

    private class FixedAppPrefs(prefs: AppPrefs) : AppPrefsSource {
        private val state = MutableStateFlow(prefs)
        override val appPrefs: Flow<AppPrefs> = state
        override suspend fun currentAppPrefs(): AppPrefs = state.value
    }

    private lateinit var db: InkVaultDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            InkVaultDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun `opened SMB zip archive appears in Recent even with openGenericArchives off and zero local folders`() =
        runTest {
            val fileName = "Chainsaw Man v01.zip"
            val sizeBytes = 42_000_000L
            val contentKey = BookIdentity.of(fileName, sizeBytes)
            val remoteUri = "inkvault-remote://nas1/Manga/Chainsaw%20Man%20v01.zip"

            val recorded = OpenedBooks(db.libraryDao()).recordRemote(
                remoteUri = remoteUri,
                serverId = "nas1",
                remotePath = "/Manga/$fileName",
                fileName = fileName,
                sizeBytes = sizeBytes,
                contentKey = contentKey,
                pageCount = 192,
            )
            assertTrue("SMB book should be persisted into library_book", recorded)
            db.progressDao().upsert(ReadingProgress(contentKey, pageIndex = 14, pageCount = 192, updatedAt = 1_000L))
            db.remoteServerDao().upsert(sampleServer())

            val feed = RoomLibraryFeed(
                repository = LibraryRepository(db.libraryDao()),
                progressDao = db.progressDao(),
                reading = LibraryReading(db),
                pageViews = db.pageViewDao(),
                appPrefsSource = FixedAppPrefs(AppPrefs(openGenericArchives = false)),
                remoteServerDao = db.remoteServerDao(),
            )

            val hasRemote = feed.observeHasRemoteServers().first()
            assertTrue("Configured SMB server must be reported", hasRemote)

            val books = feed.observeBooks().first()
            assertEquals("SMB .zip book must not be hidden by openGenericArchives=false", 1, books.size)
            assertEquals("SMB", books.single().sourceType)
            assertEquals("nas1", books.single().serverId)
            assertEquals(14, books.single().currentPage)

            val recentState = LibraryUiState.Initial.copy(
                loading = false,
                hasLocations = false,
                hasRemoteServers = hasRemote,
                section = HomeSection.RECENT,
                allBooks = books,
            ).recomputed()
            assertEquals(LibraryEmptyReason.NONE, recentState.emptyReason)
            assertEquals(1, recentState.visibleBooks.size)
            assertEquals(remoteUri, recentState.visibleBooks.single().path)
        }

    @Test fun `SMB-only user with configured server and no local folders does not see NO_LOCATIONS`() {
        val state = LibraryUiState.Initial.copy(
            loading = false,
            hasLocations = false,
            hasRemoteServers = true,
            allBooks = emptyList(),
        ).recomputed()
        assertEquals(LibraryEmptyReason.LIBRARY_EMPTY, state.emptyReason)
    }

    private fun sampleServer() = RemoteServerEntity(
        id = "nas1",
        kind = "SMB",
        label = "Home NAS",
        host = "192.168.1.10",
        port = 445,
        share = "comics",
        rootPath = "/",
        baseUrl = "",
        username = "reader",
        isGuest = false,
        securityMode = "SIGNING_REQUIRED",
        useTls = false,
        allowCleartext = false,
        usesApiKey = false,
        createdAt = 100L,
    )
}
