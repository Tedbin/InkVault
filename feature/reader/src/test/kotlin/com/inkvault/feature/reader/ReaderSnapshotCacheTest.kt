package com.inkvault.feature.reader

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReaderSnapshotCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test fun `saves and retrieves snapshot bytes by bookId and pageIndex and resolves uri pointer`() {
        val cache = ReaderSnapshotCache(tmp.root, maxBytes = 1024L * 1024L)
        val payload = ByteArray(2048) { (it % 251).toByte() }
        val uri = "smb://192.168.1.10/share/003-2.pdf"

        cache.saveBytes(bookId = "book-1", pageIndex = 43, uri = uri, jpegBytes = payload)

        assertArrayEquals(payload, cache.readBytes("book-1", 43))
        assertEquals("book-1" to 43, cache.readUriPointer(uri))
        assertNull(cache.readBytes("book-1", 44))
    }

    @Test fun `enforces strict LRU disk cap by evicting oldest snapshots first`() {
        // Cap allows 2x 1000-byte snapshots plus small metadata, not 3x.
        val cache = ReaderSnapshotCache(tmp.root, maxBytes = 2200L)
        val p1 = ByteArray(1000) { 1 }
        val p2 = ByteArray(1000) { 2 }
        val p3 = ByteArray(1000) { 3 }

        cache.saveBytes("book-a", 1, uri = null, jpegBytes = p1)
        Thread.sleep(15)
        cache.saveBytes("book-a", 2, uri = null, jpegBytes = p2)
        Thread.sleep(15)
        // Touch page 1 so page 2 becomes the least-recently-used entry.
        assertNotNull(cache.readBytes("book-a", 1))
        Thread.sleep(15)
        cache.saveBytes("book-a", 3, uri = null, jpegBytes = p3)

        assertTrue("totalBytes (${cache.totalBytes()}) must stay <= maxBytes", cache.totalBytes() <= 2200L)
        assertNull("oldest untouched entry (page 2) must be evicted", cache.readBytes("book-a", 2))
        assertArrayEquals(p1, cache.readBytes("book-a", 1))
        assertArrayEquals(p3, cache.readBytes("book-a", 3))
    }

    @Test fun `stores snapshots under cacheDir reader_snapshots for clean cache clearing`() {
        val cache = ReaderSnapshotCache(tmp.root)
        cache.saveBytes("book-z", 0, uri = "file:///sample.pdf", jpegBytes = ByteArray(128) { 7 })
        val dir = tmp.root.resolve(ReaderSnapshotCache.DIR_NAME)
        assertTrue(dir.isDirectory)
        assertTrue(dir.listFiles()?.isNotEmpty() == true)
    }
}
