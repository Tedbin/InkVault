package com.inkvault.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteFolderSnapshotStoreTest {

    @Test
    fun pruneContainedWatchedFoldersRemovesDescendantsOnSameServerOnly() {
        val input = listOf(
            WatchedFolderKey("s1", "/ACG/Manga/3D"),
            WatchedFolderKey("s1", "/ACG/Manga/"),
            WatchedFolderKey("s1", "/ACG/Manga2"),
            WatchedFolderKey("s2", "/ACG/Manga/3D"),
        )
        val pruned = pruneContainedWatchedFolders(input)
        assertEquals(
            listOf(
                WatchedFolderKey("s1", "/ACG/Manga"),
                WatchedFolderKey("s1", "/ACG/Manga2"),
                WatchedFolderKey("s2", "/ACG/Manga/3D"),
            ),
            pruned,
        )
    }

    @Test
    fun attributeToDeepestWatchedFolderPicksMostSpecificSubfolder() {
        val watched = listOf(
            WatchedFolderKey("s1", "/ACG"),
            WatchedFolderKey("s1", "/ACG/Manga"),
            WatchedFolderKey("s1", "/ACG/Manga/3D"),
        )
        val attr = attributeToDeepestWatchedFolder("s1", "/ACG/Manga/3D/AuthorA/vol1.cbz", watched)
        assertEquals(WatchedFolderKey("s1", "/ACG/Manga/3D"), attr)
        assertFalse(isDescendantOrSameRemotePath("/ACG/Manga2/vol1.cbz", "/ACG/Manga"))
        assertTrue(isDescendantOrSameRemotePath("/ACG/Manga/3D", "/"))
    }

    private fun file(path: String, size: Long, mtime: Long) = RemoteDiscoveredFile(
        serverId = "s1",
        path = path,
        name = path.substringAfterLast('/'),
        sizeBytes = size,
        lastModifiedMs = mtime,
        readerUri = "inkvault-remote://s1$path",
    )

    @Test
    fun initialBaselineIsSilentAndOnlySubsequentAdditionsBecomeNewArrivals() {
        val f1 = file("/Manga/3D/old1.cbz", 100L, 10L)
        val f2 = file("/Manga/3D/sub/old2.pdf", 200L, 20L)

        // First walk: captures silent baseline, zero new arrivals.
        val afterBaseline = reduceRecursiveWalkSnapshot(
            previous = ServerFolderSnapshot(),
            serverId = "s1",
            scannedRoot = "/Manga/3D",
            coveredWatchedRoots = listOf("/Manga/3D"),
            foundFiles = listOf(f1, f2),
            nowMs = 1000L,
        )
        assertTrue(afterBaseline.newArrivals.isEmpty())
        assertTrue("/Manga/3D" in afterBaseline.baselinedRoots)

        // Second walk: new file added in a nested subfolder.
        val f3 = file("/Manga/3D/sub/new3.pdf", 300L, 30L)
        val afterSecond = reduceRecursiveWalkSnapshot(
            previous = afterBaseline,
            serverId = "s1",
            scannedRoot = "/Manga/3D",
            coveredWatchedRoots = listOf("/Manga/3D"),
            foundFiles = listOf(f1, f2, f3),
            nowMs = 2000L,
        )
        assertEquals(listOf("/Manga/3D/sub/new3.pdf"), afterSecond.newArrivals.map { it.path })
    }

    @Test
    fun starringParentFolderAfterChildBaselineDoesNotFloodSiblingFilesAsNew() {
        val childOld = file("/Manga/3D/a.cbz", 100L, 10L)
        val afterChildBase = reduceRecursiveWalkSnapshot(
            previous = ServerFolderSnapshot(),
            serverId = "s1",
            scannedRoot = "/Manga/3D",
            coveredWatchedRoots = listOf("/Manga/3D"),
            foundFiles = listOf(childOld),
            nowMs = 1000L,
        )

        // Now user ALSO stars parent `/Manga`. Pruned walk scans `/Manga` once and sees sibling
        // `/Manga/2D/existing.cbz` plus brand-new `/Manga/3D/brand_new.cbz`.
        val siblingOld = file("/Manga/2D/existing.cbz", 150L, 15L)
        val childNew = file("/Manga/3D/brand_new.cbz", 250L, 25L)

        val afterParentAdded = reduceRecursiveWalkSnapshot(
            previous = afterChildBase,
            serverId = "s1",
            scannedRoot = "/Manga",
            coveredWatchedRoots = listOf("/Manga", "/Manga/3D"),
            foundFiles = listOf(childOld, siblingOld, childNew),
            nowMs = 2000L,
        )
        // Sibling old file MUST be baselined silently, while genuine new file in baselined 3D IS caught!
        assertEquals(listOf("/Manga/3D/brand_new.cbz"), afterParentAdded.newArrivals.map { it.path })
        assertTrue("/Manga/2D/existing.cbz" in afterParentAdded.knownPaths)
        assertTrue("/Manga" in afterParentAdded.baselinedRoots)
    }

    @Test
    fun prunedUnchangedLeafDirectoryPreservesExistingArrivalsAndDirMeta() {
        val f1 = file("/Manga/3D/LeafA/old.cbz", 100L, 10L)
        val afterBase = reduceRecursiveWalkSnapshot(
            previous = ServerFolderSnapshot(),
            serverId = "s1",
            scannedRoot = "/Manga/3D",
            coveredWatchedRoots = listOf("/Manga/3D"),
            foundFiles = listOf(f1),
            nowMs = 1000L,
            dirMetaUpdates = mapOf("/Manga/3D/LeafA" to WatchedDirMeta(500L, hasSubdirs = false)),
        )
        val f2 = file("/Manga/3D/LeafA/new.pdf", 200L, 20L)
        val afterNew = reduceRecursiveWalkSnapshot(
            previous = afterBase,
            serverId = "s1",
            scannedRoot = "/Manga/3D",
            coveredWatchedRoots = listOf("/Manga/3D"),
            foundFiles = listOf(f1, f2),
            nowMs = 2000L,
            dirMetaUpdates = mapOf("/Manga/3D/LeafA" to WatchedDirMeta(600L, hasSubdirs = false)),
        )
        assertEquals(listOf("/Manga/3D/LeafA/new.pdf"), afterNew.newArrivals.map { it.path })

        // Next sync prunes LeafA (unchanged mtime 600L) so foundFiles omits LeafA's files.
        val afterPrunedSync = reduceRecursiveWalkSnapshot(
            previous = afterNew,
            serverId = "s1",
            scannedRoot = "/Manga/3D",
            coveredWatchedRoots = listOf("/Manga/3D"),
            foundFiles = emptyList(),
            nowMs = 3000L,
            dirMetaUpdates = mapOf("/Manga/3D/LeafA" to WatchedDirMeta(600L, hasSubdirs = false)),
            prunedLeafDirs = setOf("/Manga/3D/LeafA"),
        )
        assertEquals(listOf("/Manga/3D/LeafA/new.pdf"), afterPrunedSync.newArrivals.map { it.path })
        assertEquals(WatchedDirMeta(600L, hasSubdirs = false), afterPrunedSync.dirMeta["/Manga/3D/LeafA"])
    }
}
