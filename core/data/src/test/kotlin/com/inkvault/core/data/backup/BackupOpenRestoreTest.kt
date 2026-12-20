package com.inkvault.core.data.backup

import com.inkvault.core.data.ReadingProgress
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupOpenRestoreTest : BackupFixture() {
    @Test fun `opening first cannot beat a backup position including an epoch-zero backup`() = runTest {
        for (time in listOf(0L, 100L)) {
            val id = "book-$time.cbz:100"
            db.progressDao().recordOpened(id, 100, 1000)
            val saved = ReadingProgress(id, 80, 100, time)
            val bytes = BackupWriter.write(BackupData("test", progress = listOf(saved)))
            val result = repository.restore(bytes.inputStream()) as RestoreResult.Complete
            assertEquals(1, result.progress)
            assertEquals(saved, db.progressDao().get(id))
            assertEquals(RestoreResult.Complete(0), repository.restore(bytes.inputStream()))
        }
    }

    @Test fun `an identical epoch-zero first-page backup stays idempotent`() = runTest {
        val id = "book.cbz:100"
        db.progressDao().recordOpened(id, 100, 1000)
        val saved = ReadingProgress(id, 0, 100, 0)
        val bytes = BackupWriter.write(BackupData("test", progress = listOf(saved)))
        assertEquals(RestoreResult.Complete(0), repository.restore(bytes.inputStream()))
    }

    @Test fun `reopening cannot make an older position beat a newer backup`() = runTest {
        val id = "book.cbz:100"
        db.progressDao().upsert(ReadingProgress(id, 20, 100, 100))
        db.progressDao().recordOpened(id, 100, 1000)
        val saved = ReadingProgress(id, 80, 100, 200)
        repository.restore(BackupWriter.write(BackupData("test", progress = listOf(saved))).inputStream())
        assertEquals(saved, db.progressDao().get(id))
    }

    @Test fun `legacy first-page backups cannot turn an unread book into started`() = runTest {
        val id = "legacy.cbz:100"
        val data = BackupData("old", progress = listOf(ReadingProgress(id, 0, 100, 500)))
        val bytes = BackupWriter.write(data)
        repeat(2) {
            assertEquals(RestoreResult.Complete(0), repository.restore(bytes.inputStream()))
            assertNull(db.progressDao().get(id))
        }
    }

    @Test fun `first-page backups still merge when a local opening exists`() = runTest {
        val id = "opened.cbz:100"
        db.progressDao().recordOpened(id, 100, 1000)
        val saved = ReadingProgress(id, 0, 100, 500)
        val bytes = BackupWriter.write(BackupData("old", progress = listOf(saved)))
        assertEquals(RestoreResult.Complete(1, progress = 1), repository.restore(bytes.inputStream()))
        assertEquals(saved, db.progressDao().get(id))
        assertEquals(RestoreResult.Complete(0), repository.restore(bytes.inputStream()))
    }

}
