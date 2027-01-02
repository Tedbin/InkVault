package com.inkvault.core.data

import android.app.ActivityManager
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DataModule {

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): InkVaultDatabase =
        // No destructive fallback: reading progress, favourites and bookmarks are user data.
        // Earlier schema steps have AutoMigrations (exported schemas, checked in CI), so the
        // fallback only ever fired on a DOWNGRADE — an older build installed over a newer one —
        // and it silently erased a reader's every position. Now that case fails loudly on launch
        // instead, and installing the newer build again opens the data intact.
        Room.databaseBuilder(context, InkVaultDatabase::class.java, "inkvault.db")
            .addMigrations(LegacyUnreadMigration).build()

    @Provides
    fun progressDao(db: InkVaultDatabase): ProgressDao = db.progressDao()

    /**
     * Missing until the library screen became the first thing to inject it. The table and DAO
     * shipped, the repository shipped, and nothing could obtain one through Hilt — which only
     * validates bindings something actually requests, so it compiled cleanly the whole time.
     */
    @Provides
    fun libraryDao(db: InkVaultDatabase): LibraryDao = db.libraryDao()

    @Provides
    fun bookFactsDao(db: InkVaultDatabase): BookFactsDao = db.bookFactsDao()

    /** Reading history's store. The table and ReadingHistory shipped; nothing could inject them. */
    @Provides
    fun pageViewDao(db: InkVaultDatabase): PageViewDao = db.pageViewDao()

    @Provides
    fun bookmarkDao(db: InkVaultDatabase): BookmarkDao = db.bookmarkDao()

    @Provides
    fun bookPrefsDao(db: InkVaultDatabase): BookPrefsDao = db.bookPrefsDao()

    @Provides
    fun remoteServerDao(db: InkVaultDatabase): RemoteServerDao = db.remoteServerDao()

    @Provides
    fun storageLocationDao(db: InkVaultDatabase): StorageLocationDao = db.storageLocationDao()

    @Provides
    fun remoteDirSnapshotDao(db: InkVaultDatabase): RemoteDirSnapshotDao = db.remoteDirSnapshotDao()

    @Provides
    fun offlineCopyDao(db: InkVaultDatabase): OfflineCopyDao = db.offlineCopyDao()

    @Provides
    @Singleton
    @RemoteFolderBookmarksDataStore
    fun remoteFolderBookmarksDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.remoteFolderBookmarksDataStore

    @Provides
    @Singleton
    @RemoteFolderSnapshotDataStore
    fun remoteFolderSnapshotDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.remoteFolderSnapshotDataStore

    /** Total device RAM, the input to the cache ceiling (see MemoryBudget). */
    @Provides
    @Singleton
    @TotalRamBytes
    fun totalRamBytes(@ApplicationContext context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }
}

@javax.inject.Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class TotalRamBytes
