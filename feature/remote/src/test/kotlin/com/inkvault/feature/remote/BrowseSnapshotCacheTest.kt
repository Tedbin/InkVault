package com.inkvault.feature.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowseSnapshotCacheTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `persisted snapshots survive cold restart and warm up into synchronous memory`() {
        val cacheFile = File(tmp.root, "browse_dir_snapshots.json")
        val entries = listOf(
            RemoteEntry("3D", "/3D", isDirectory = true, sizeBytes = 0L, lastModifiedMs = 1000L),
            RemoteEntry("003-1.pdf", "/3D/003-1.pdf", isDirectory = false, sizeBytes = 123456L, lastModifiedMs = 2000L),
        )
        val writerCache = BrowseSnapshotCache(cacheFile)
        writerCache.put(
            serverId = "srv-1",
            path = "/3D",
            snapshot = BrowseDirSnapshot(rootPath = "/", serverTitle = "192.168.11.100", entries = entries),
            recordAsLastPath = true,
        )
        // Wait briefly for single-thread atomic write to land on disk.
        val deadline = System.currentTimeMillis() + 3_000L
        while (!cacheFile.isFile && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val coldCache = BrowseSnapshotCache(cacheFile)
        coldCache.warmUp()
        assertEquals("/3D", coldCache.lastPath("srv-1"))
        assertEquals("192.168.11.100", coldCache.serverTitle("srv-1"))
        val snap = coldCache.get("srv-1", "/3D")
        assertNotNull(snap)
        assertEquals("/", snap!!.rootPath)
        assertEquals("192.168.11.100", snap.serverTitle)
        assertEquals(entries, snap.entries)
    }
}
