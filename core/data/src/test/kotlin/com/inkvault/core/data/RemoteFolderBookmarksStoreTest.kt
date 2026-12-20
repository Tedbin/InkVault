package com.inkvault.core.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class RemoteFolderBookmarksStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(scope: TestScope): RemoteFolderBookmarksStore {
        val file = File(tempFolder.newFolder(), "remote_folder_bookmarks.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope.backgroundScope) { file }
        return RemoteFolderBookmarksStore(dataStore)
    }

    @Test
    fun `togglePinned adds renames and unpins SMB folder shortcuts`() = runTest {
        val store = newStore(this)
        assertTrue(store.observeAllPinned().first().isEmpty())

        assertTrue(store.togglePinned("srv-1", "/ACG/Manga/"))
        val afterAdd = store.observeAllPinned().first()
        assertEquals(1, afterAdd.size)
        assertEquals("srv-1", afterAdd[0].serverId)
        assertEquals("/ACG/Manga", afterAdd[0].path)
        assertEquals("Manga", afterAdd[0].effectiveLabel)

        store.renamePinnedAlias("srv-1", "/ACG/Manga", "My NAS Manga")
        assertEquals("My NAS Manga", store.observeAllPinned().first()[0].effectiveLabel)

        store.unpin("srv-1", "/ACG/Manga")
        assertTrue(store.observeAllPinned().first().isEmpty())
    }

    @Test
    fun `toggleFavorite tracks SMB directories independently of pinned shortcuts`() = runTest {
        val store = newStore(this)
        assertTrue(store.toggleFavorite("srv-2", "/Share/Artbooks", "Artbooks"))
        assertEquals(setOf("/Share/Artbooks"), store.observeFavoritesForServer("srv-2").first())
        assertTrue(store.observePinnedForServer("srv-2").first().isEmpty())

        assertFalse(store.toggleFavorite("srv-2", "/Share/Artbooks"))
        assertTrue(store.observeAllFavorites().first().isEmpty())
    }

    @Test
    fun `rejects parent traversal and non-absolute paths`() = runTest {
        val store = newStore(this)
        assertFalse(store.togglePinned("srv-1", "../etc"))
        assertFalse(store.toggleFavorite("srv-1", "relative/path"))
        assertTrue(store.observeAllPinned().first().isEmpty())
        assertTrue(store.observeAllFavorites().first().isEmpty())
    }
}
