package com.inkvault.core.data.backup

import com.inkvault.core.data.InkVaultDatabase
import com.inkvault.core.data.ReadingProgress

/** Invoked only inside the caller's Room transaction. Existing data is never deleted. */
internal suspend fun InkVaultDatabase.mergeBackup(data: BackupData): ReadingChanges {
    val dao = backupDao()
    val changed = mutableSetOf<String>()
    val oldTimes = data.bookPrefs.associate { row ->
        row.bookId to lastBackupRead(row.bookId)
    }
    val importedRead = data.history.groupBy { it.bookKey }.mapValues { (_, views) -> views.maxOf { it.atEpochMs } }
    val importedProgress = data.progress.associateBy { it.bookId }
    var written = 0
    data.progress.forEach { row ->
        val existing = progressDao().get(row.bookId)
        if (row.shouldReplace(existing)) {
            progressDao().upsert(row)
            changed += row.bookId
            written++
        }
    }
    data.bookPrefs.forEach { row ->
        val old = bookPrefsDao().get(row.bookId)
        val newTime = maxOf(importedProgress[row.bookId]?.updatedAt ?: -1, importedRead[row.bookId] ?: -1)
        if (old != row && (old == null || newTime > oldTimes.getValue(row.bookId))) {
            bookPrefsDao().upsert(row)
            changed += row.bookId
        }
    }
    val newestBookmarks = data.bookmarks.groupBy { it.bookId to it.pageIndex }.values
        .map { rows -> rows.maxBy { it.createdAt } }
    newestBookmarks.forEach { row ->
        if (row.createdAt > (dao.bookmark(row.bookId, row.pageIndex)?.createdAt ?: -1)) {
            bookmarkDao().add(row)
            changed += row.bookId
        }
    }
    val newViews = data.history.distinctBy { Triple(it.bookKey, it.page, it.atEpochMs) }
        .filter { !dao.hasView(it.bookKey, it.page, it.atEpochMs) }
    pageViewDao().record(newViews)
    changed += newViews.map { it.bookKey }
    val unmatched = data.favourites.filterNot { dao.hasBook(it) }.toSet()
    val applied = (data.favourites - unmatched).filter { dao.addFavourite(it) > 0 }
    changed += applied
    return ReadingChanges(changed, written, applied.size, unmatched)
}

private suspend fun InkVaultDatabase.lastBackupRead(identity: String): Long =
    maxOf(progressDao().get(identity)?.updatedAt ?: -1, backupDao().lastRead(identity) ?: -1)

private fun ReadingProgress?.isOpeningOnly(): Boolean = this != null && pageIndex == 0 && updatedAt == 0L

private fun ReadingProgress.shouldReplace(existing: ReadingProgress?): Boolean {
    // Pre-upgrade page 0 meant Mark unread. With no local row, do not resurrect that state.
    // This also skips genuine text-EPUB chapter-0 backups: the old format cannot distinguish them.
    if (existing == null && pageIndex == 0) return false
    return this != existing && (existing.isOpeningOnly() || updatedAt > (existing?.updatedAt ?: -1))
}
