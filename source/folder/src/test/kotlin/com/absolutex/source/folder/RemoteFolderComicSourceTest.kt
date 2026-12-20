package com.absolutex.source.folder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RemoteFolderComicSourceTest {

    @Test fun `pages sort naturally over file name`() {
        val source = RemoteFolderComicSource.open(
            listOf("/vol1/10.jpg", "/vol1/2.jpg", "/vol1/1.jpg", "/vol1/20.jpg", "/vol1/3.jpg"),
        ) { ByteArray(0) }
        assertEquals(
            listOf("1.jpg", "2.jpg", "3.jpg", "10.jpg", "20.jpg"),
            source.pages.map { it.entryName },
        )
        assertEquals(listOf(0, 1, 2, 3, 4), source.pages.map { it.index })
    }

    @Test fun `zero padding and mixed padding stay deterministic`() {
        val source = RemoteFolderComicSource.open(
            listOf("/c/page007.jpg", "/c/page10.jpg", "/c/page8.jpg", "/c/page09.jpg"),
        ) { ByteArray(0) }
        assertEquals(
            listOf("page007.jpg", "page8.jpg", "page09.jpg", "page10.jpg"),
            source.pages.map { it.entryName },
        )
    }

    @Test fun `non-image files and archiver litter are dropped`() {
        val source = RemoteFolderComicSource.open(
            listOf(
                "/c/001.jpg",
                "/c/notes.txt",
                "/c/Thumbs.db",
                "/c/.DS_Store",
                "/c/._001.jpg",
                "/c/002.webp",
            ),
        ) { ByteArray(0) }
        assertEquals(listOf("001.jpg", "002.webp"), source.pages.map { it.entryName })
    }

    @Test fun `openPage passes full remote path to readBytes lazily`() {
        val requested = mutableListOf<String>()
        val data = mapOf(
            "/comics/vol1/10.jpg" to "ten".toByteArray(),
            "/comics/vol1/2.jpg" to "two".toByteArray(),
            "/comics/vol1/1.jpg" to "one".toByteArray(),
        )
        val source = RemoteFolderComicSource.open(data.keys.toList()) { path ->
            requested += path
            data.getValue(path)
        }
        assertTrue("opening must not read files", requested.isEmpty())
        assertEquals("one", String(source.openPage(0).use { it.readBytes() }))
        assertEquals("two", String(source.openPage(1).use { it.readBytes() }))
        assertEquals("ten", String(source.openPage(2).use { it.readBytes() }))
        assertEquals(
            listOf("/comics/vol1/1.jpg", "/comics/vol1/2.jpg", "/comics/vol1/10.jpg"),
            requested,
        )
    }

    @Test fun `openCover reads first page in reading order`() {
        val data = mapOf(
            "/c/9.png" to "nine".toByteArray(),
            "/c/1.png" to "one".toByteArray(),
        )
        val source = RemoteFolderComicSource.open(data.keys.toList()) { data.getValue(it) }
        assertEquals("one", String(source.openCover().use { it.readBytes() }))
    }

    @Test fun `empty folder is empty book and throws bounds error`() {
        val source = RemoteFolderComicSource.open(emptyList()) { ByteArray(0) }
        assertTrue(source.pages.isEmpty())
        val error = assertThrows(IndexOutOfBoundsException::class.java) { source.openPage(0) }
        assertEquals("page 0 of 0", error.message)
    }

    @Test fun `out of range page throws descriptive bounds error`() {
        val source = RemoteFolderComicSource.open(listOf("/c/001.jpg")) { ByteArray(0) }
        assertEquals("page 1 of 1", assertThrows(IndexOutOfBoundsException::class.java) { source.openPage(1) }.message)
        assertEquals("page -1 of 1", assertThrows(IndexOutOfBoundsException::class.java) { source.openPage(-1) }.message)
    }

    @Test fun `IOException from read callback propagates`() {
        val source = RemoteFolderComicSource.open(listOf("/c/001.jpg")) {
            throw IOException("remote read failed")
        }
        assertThrows(IOException::class.java) { source.openPage(0) }
    }

    @Test fun `openEntries carries sizes through sort and close leaves source readable`() {
        val source = RemoteFolderComicSource.openEntries(
            entries = listOf(
                RemoteFolderPage(path = "/c/10.jpg", sizeBytes = 100L),
                RemoteFolderPage(path = "/c/2.jpg", sizeBytes = 20L),
                RemoteFolderPage(path = "/c/readme.txt", sizeBytes = 999L),
            ),
            readBytes = { it.toByteArray() },
        )
        assertEquals(listOf(20L, 100L), source.pages.map { it.sizeBytes })
        source.close()
        assertEquals("/c/2.jpg", String(source.openPage(0).use { it.readBytes() }))
    }

    @Test fun `concurrent reads each receive their own bytes`() {
        val count = 24
        val paths = (1..count).map { "/c/%03d.jpg".format(it) }
        val source = RemoteFolderComicSource.open(paths) { it.toByteArray() }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = source.pages.indices.map { i ->
                Callable { String(source.openPage(i).use { it.readBytes() }) }
            }
            val got = pool.invokeAll(tasks).map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(paths, got)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `non-ascii names sort naturally`() {
        val source = RemoteFolderComicSource.open(
            listOf("/c/ページ_002.jpg", "/c/ページ_010.jpg", "/c/ページ_001.jpg"),
        ) { ByteArray(0) }
        assertArrayEquals(
            arrayOf("ページ_001.jpg", "ページ_002.jpg", "ページ_010.jpg"),
            source.pages.map { it.entryName }.toTypedArray(),
        )
    }
}
