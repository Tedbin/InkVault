package com.inkvault.core.data.backup

import com.inkvault.core.data.LibraryRepository
import com.inkvault.core.data.settings.pendingFavourites
import com.inkvault.core.data.settings.restoreBackup
import com.inkvault.core.scan.LibraryChange
import com.inkvault.core.scan.LibraryScanner
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PendingFavouritesTest : BackupFixture() {
    private fun repo() = LibraryRepository(db.libraryDao(), LibraryScanner(), { 100L }, pending)

    @Test fun `scan applies matching pending entries and clears only those entries`() = runTest {
        val book = tmp.newFile("a.cbz").apply { writeBytes(ByteArray(16)) }
        settings.restoreBackup(emptyMap(), setOf("a.cbz:16", "missing.cbz:16"))
        repo().scanLocation(tmp.root)
        assertTrue(db.libraryDao().allOnce().single().isFavorite)
        assertEquals(setOf("missing.cbz:16"), settings.pendingFavourites())
        repo().scanLocation(tmp.root)
        assertTrue(db.libraryDao().allOnce().single().isFavorite)
        assertEquals(book.path, db.libraryDao().allOnce().single().path)
    }

    @Test fun `delta upsert applies pending favourites and imports union existing favourites`() = runTest {
        val book = tmp.newFile("a.cbz").apply { writeBytes(ByteArray(16)) }
        settings.restoreBackup(emptyMap(), setOf("a.cbz:16"))
        repo().applyChange(LibraryChange.Added(book.path), tmp.root)
        assertTrue(db.libraryDao().allOnce().single().isFavorite)
        assertTrue(settings.pendingFavourites().isEmpty())
        repository.restore(BackupWriter.write(BackupData("test")).inputStream())
        assertTrue(db.libraryDao().allOnce().single().isFavorite)
        repo().upsertFavorite(book.path, false)
        repository.restore(BackupWriter.write(BackupData("test", favourites = setOf("a.cbz:16"))).inputStream())
        assertTrue(db.libraryDao().allOnce().single().isFavorite)
        assertTrue(settings.pendingFavourites().isEmpty())
    }

    @Test fun `failed pending clear preserves retry and does not lose the favourite`() = runTest {
        val book = tmp.newFile("a.cbz").apply { writeBytes(ByteArray(16)) }
        settings.restoreBackup(emptyMap(), setOf("a.cbz:16"))
        failSettings = true
        assertThrows(java.io.IOException::class.java) {
            kotlinx.coroutines.runBlocking { repo().applyChange(LibraryChange.Added(book.path), tmp.root) }
        }
        assertTrue(db.libraryDao().allOnce().single().isFavorite)
        assertEquals(setOf("a.cbz:16"), settings.pendingFavourites())
        failSettings = false
        repo().scanLocation(tmp.root)
        assertTrue(settings.pendingFavourites().isEmpty())
    }
    @Test fun `matched favourites do not consume pending capacity or count unchanged rows`() = runTest {
        tmp.newFile("a.cbz").writeBytes(ByteArray(16))
        repo().scanLocation(tmp.root)
        val old = (1..MAX_PENDING_FAVOURITES).map { "old$it:1" }.toSet()
        settings.restoreBackup(emptyMap(), old, 10)
        val data = BackupData("test", favourites = setOf("a.cbz:16"))
        val first = repository.restore(BackupWriter.write(data).inputStream(), 20)
        assertEquals(RestoreResult.Complete(1, favourites = 1), first)
        assertEquals(old, settings.pendingFavourites())
        assertEquals(RestoreResult.Complete(0), repository.restore(BackupWriter.write(data).inputStream(), 20))
        val settingsOnly = BackupData("test", preferences = mapOf("true_black" to false))
        assertEquals(RestoreResult.Complete(0, settingsChanged = true),
            repository.restore(BackupWriter.write(settingsOnly).inputStream(), 30))
        assertEquals(MAX_PENDING_FAVOURITES, settings.pendingFavourites().size)
    }

    @Test fun `full pending set drops oldest entries and keeps new unmatched favourites`() = runTest {
        settings.restoreBackup(emptyMap(), setOf("first:1"), 10)
        val rest = (1 until MAX_PENDING_FAVOURITES).map { "other$it:1" }.toSet()
        settings.restoreBackup(emptyMap(), rest + "first:1", 20)
        val data = BackupData("test", favourites = setOf("latest:1"))
        assertEquals(RestoreResult.Complete(1, favourites = 1, pendingDropped = 1),
            repository.restore(BackupWriter.write(data).inputStream(), 30))
        assertEquals(rest + "latest:1", settings.pendingFavourites())
        assertEquals(RestoreResult.Complete(0), repository.restore(BackupWriter.write(data).inputStream(), 40))
    }

}
