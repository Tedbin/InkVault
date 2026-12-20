package com.absolutex.core.scan

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SmbIncrementalScannerTest {

    private fun dir(name: String, path: String, mtime: Long = 100L) =
        RemoteScanEntry(name = name, path = path, isDirectory = true, lastModifiedMs = mtime)

    private fun file(name: String, path: String, size: Long = 100L, mtime: Long = 100L) =
        RemoteScanEntry(name = name, path = path, isDirectory = false, sizeBytes = size, lastModifiedMs = mtime)

    private class FakeRemoteTree(
        val entries: MutableMap<String, List<RemoteScanEntry>> = mutableMapOf(),
        val mtimes: MutableMap<String, Long> = mutableMapOf(),
    ) {
        val listCalls = mutableListOf<String>()
        val statCalls = mutableListOf<String>()

        val lister = RemoteDirectoryLister { path ->
            listCalls.add(path)
            entries[path].orEmpty()
        }

        val stat: suspend (String) -> Long? = { path ->
            statCalls.add(path)
            mtimes[path]
        }
    }

    @Test
    fun `initial full scan finds containers, image folders, skips junk and produces snapshots`() = runBlocking {
        val tree = FakeRemoteTree(
            entries = mutableMapOf(
                "/comics" to listOf(
                    file("Batman 001.cbz", "/comics/Batman 001.cbz", size = 1024),
                    file("Notes.txt", "/comics/Notes.txt", size = 64),
                    file("Thumbs.db", "/comics/Thumbs.db", size = 16),
                    dir("__MACOSX", "/comics/__MACOSX", mtime = 10L),
                    dir(".trash", "/comics/.trash", mtime = 10L),
                    dir("Chapter 1", "/comics/Chapter 1", mtime = 200L),
                    dir("SingleImage", "/comics/SingleImage", mtime = 300L),
                ),
                "/comics/__MACOSX" to listOf(
                    file("junk.cbz", "/comics/__MACOSX/junk.cbz"),
                ),
                "/comics/.trash" to listOf(
                    file("deleted.cbz", "/comics/.trash/deleted.cbz"),
                ),
                "/comics/Chapter 1" to listOf(
                    file("001.jpg", "/comics/Chapter 1/001.jpg", size = 500),
                    file("002.png", "/comics/Chapter 1/002.png", size = 700),
                ),
                "/comics/SingleImage" to listOf(
                    file("only.jpg", "/comics/SingleImage/only.jpg", size = 400),
                ),
            ),
            mtimes = mutableMapOf(
                "/comics" to 100L,
                "/comics/Chapter 1" to 200L,
                "/comics/SingleImage" to 300L,
            ),
        )

        val result = SmbIncrementalScanner().scan(
            rootPath = "/comics",
            lister = tree.lister,
            rootLastModifiedMs = 100L,
            statLastModifiedMs = tree.stat,
        )

        assertTrue(result.completedCleanly)
        assertTrue(result.allowStaleDeletion)
        assertTrue(result.failedDirs.isEmpty())

        assertEquals(2, result.discoveredBooks.size)
        val cbz = result.discoveredBooks[0]
        assertEquals("/comics/Batman 001.cbz", cbz.path)
        assertEquals("Batman 001.cbz", cbz.displayName)
        assertEquals(1024L, cbz.sizeBytes)
        assertFalse(cbz.isImageFolder)

        val folder = result.discoveredBooks[1]
        assertEquals("/comics/Chapter 1", folder.path)
        assertEquals("Chapter 1", folder.displayName)
        assertEquals(1200L, folder.sizeBytes)
        assertTrue(folder.isImageFolder)
        assertEquals(2, folder.imageCount)

        assertEquals(setOf("/comics", "/comics/Chapter 1", "/comics/SingleImage"), result.updatedSnapshots.keys)
        assertEquals(100L, result.updatedSnapshots["/comics"]?.lastModifiedMs)
        assertEquals(200L, result.updatedSnapshots["/comics/Chapter 1"]?.lastModifiedMs)
    }

    @Test
    fun `second scan with unchanged timestamps reuses snapshots without re-listing directories`() = runBlocking {
        val tree = FakeRemoteTree(
            entries = mutableMapOf(
                "/comics" to listOf(
                    file("Vol 1.cbz", "/comics/Vol 1.cbz", size = 200),
                    dir("Series A", "/comics/Series A", mtime = 200L),
                ),
                "/comics/Series A" to listOf(
                    file("Issue 1.cbr", "/comics/Series A/Issue 1.cbr", size = 300),
                ),
            ),
            mtimes = mutableMapOf(
                "/comics" to 100L,
                "/comics/Series A" to 200L,
            ),
        )

        val scanner = SmbIncrementalScanner()
        val first = scanner.scan(
            rootPath = "/comics",
            lister = tree.lister,
            rootLastModifiedMs = 100L,
            statLastModifiedMs = tree.stat,
        )
        assertEquals(listOf("/comics", "/comics/Series A"), tree.listCalls)

        tree.listCalls.clear()
        tree.statCalls.clear()

        val second = scanner.scan(
            rootPath = "/comics",
            previousSnapshots = first.updatedSnapshots,
            lister = tree.lister,
            rootLastModifiedMs = 100L,
            statLastModifiedMs = tree.stat,
        )

        assertTrue(second.completedCleanly)
        assertTrue(second.allowStaleDeletion)
        assertTrue("expected no re-listing on unchanged dirs, got ${tree.listCalls}", tree.listCalls.isEmpty())
        assertEquals(listOf("/comics/Series A"), tree.statCalls)
        assertEquals(first.discoveredBooks.map { it.path }, second.discoveredBooks.map { it.path })
        assertEquals(first.updatedSnapshots, second.updatedSnapshots)
    }

    @Test
    fun `deep nested subdirectory additions and deletions are detected even when root mtime is unchanged`() = runBlocking {
        val tree = FakeRemoteTree(
            entries = mutableMapOf(
                "/root" to listOf(dir("level1", "/root/level1", mtime = 100L)),
                "/root/level1" to listOf(dir("level2", "/root/level1/level2", mtime = 100L)),
                "/root/level1/level2" to listOf(
                    file("old.cbz", "/root/level1/level2/old.cbz", size = 100),
                ),
            ),
            mtimes = mutableMapOf(
                "/root" to 100L,
                "/root/level1" to 100L,
                "/root/level1/level2" to 100L,
            ),
        )

        val scanner = SmbIncrementalScanner()
        val first = scanner.scan(
            rootPath = "/root",
            lister = tree.lister,
            rootLastModifiedMs = 100L,
            statLastModifiedMs = tree.stat,
        )
        assertEquals(listOf("/root/level1/level2/old.cbz"), first.discoveredBooks.map { it.path })

        // Simulate SMB behavior: only level2's direct children changed, so root & level1 mtimes stay 100L.
        tree.entries["/root/level1/level2"] = listOf(
            file("new.cbz", "/root/level1/level2/new.cbz", size = 250),
        )
        tree.mtimes["/root/level1/level2"] = 500L
        tree.listCalls.clear()

        val second = scanner.scan(
            rootPath = "/root",
            previousSnapshots = first.updatedSnapshots,
            lister = tree.lister,
            rootLastModifiedMs = 100L,
            statLastModifiedMs = tree.stat,
        )

        assertTrue(second.completedCleanly)
        assertTrue(second.allowStaleDeletion)
        // Only the modified leaf directory was re-listed.
        assertEquals(listOf("/root/level1/level2"), tree.listCalls)
        assertEquals(listOf("/root/level1/level2/new.cbz"), second.discoveredBooks.map { it.path })
        assertEquals(500L, second.updatedSnapshots["/root/level1/level2"]?.lastModifiedMs)
    }

    @Test
    fun `without stat callback, scanner still descends into nested subdirectories and detects changes`() = runBlocking {
        val tree = FakeRemoteTree(
            entries = mutableMapOf(
                "/root" to listOf(dir("sub", "/root/sub", mtime = 100L)),
                "/root/sub" to listOf(file("a.cbz", "/root/sub/a.cbz", size = 10)),
            ),
        )

        val scanner = SmbIncrementalScanner()
        val first = scanner.scan(
            rootPath = "/root",
            lister = tree.lister,
            rootLastModifiedMs = 100L,
        )
        assertEquals(listOf("/root/sub/a.cbz"), first.discoveredBooks.map { it.path })

        // Add file in sub while rootLastModifiedMs remains 100L and no stat callback is provided.
        tree.entries["/root/sub"] = listOf(
            file("a.cbz", "/root/sub/a.cbz", size = 10),
            file("b.pdf", "/root/sub/b.pdf", size = 20),
        )

        val second = scanner.scan(
            rootPath = "/root",
            previousSnapshots = first.updatedSnapshots,
            lister = tree.lister,
            rootLastModifiedMs = 100L,
        )

        assertTrue(second.completedCleanly)
        assertTrue(second.allowStaleDeletion)
        assertEquals(listOf("/root/sub/a.cbz", "/root/sub/b.pdf"), second.discoveredBooks.map { it.path })
    }

    @Test
    fun `NAS sleep IOException disables stale deletion and preserves partial books`() = runBlocking {
        val result = scanWithSubdirFailure { throw IOException("NAS sleeping / unreachable") }

        assertFalse(result.completedCleanly)
        assertFalse(result.allowStaleDeletion)
        assertEquals(listOf("/root/failing"), result.failedDirs)
        assertEquals(listOf("/root/ok.cbz", "/root/good/chapter.cbz"), result.discoveredBooks.map { it.path })
    }

    @Test
    fun `permission denied SecurityException disables stale deletion and preserves partial books`() = runBlocking {
        val result = scanWithSubdirFailure { throw SecurityException("Access denied") }

        assertFalse(result.completedCleanly)
        assertFalse(result.allowStaleDeletion)
        assertEquals(listOf("/root/failing"), result.failedDirs)
        assertEquals(listOf("/root/ok.cbz", "/root/good/chapter.cbz"), result.discoveredBooks.map { it.path })
    }

    @Test
    fun `timeout or cancellation disables stale deletion stops walking and preserves already discovered books`() = runBlocking {
        val visited = mutableListOf<String>()
        val lister = RemoteDirectoryLister { path ->
            visited.add(path)
            when (path) {
                "/root" -> listOf(
                    file("first.cbz", "/root/first.cbz", size = 100),
                    dir("cancel_here", "/root/cancel_here", mtime = 10L),
                    dir("after_cancel", "/root/after_cancel", mtime = 10L),
                )
                "/root/cancel_here" -> throw CancellationException("scan cancelled mid-walk")
                "/root/after_cancel" -> listOf(file("never.cbz", "/root/after_cancel/never.cbz"))
                else -> emptyList()
            }
        }

        val result = SmbIncrementalScanner().scan(rootPath = "/root", lister = lister)

        assertFalse(result.completedCleanly)
        assertFalse(result.allowStaleDeletion)
        assertEquals(listOf("/root/cancel_here"), result.failedDirs)
        assertEquals(listOf("/root/first.cbz"), result.discoveredBooks.map { it.path })
        assertFalse("must stop immediately after cancellation", "/root/after_cancel" in visited)
    }

    @Test
    fun `failed stat lookup preserves previous snapshot and disables stale deletion`() = runBlocking {
        val prior = mapOf(
            "/root" to DirSnapshot("/root", 100L, listOf(file("kept.cbz", "/root/kept.cbz", 50))),
        )
        val result = SmbIncrementalScanner().scan(
            rootPath = "/root",
            previousSnapshots = prior,
            lister = { throw AssertionError("must not list when stat fails") },
            statLastModifiedMs = { throw IOException("timeout during stat") },
        )

        assertFalse(result.completedCleanly)
        assertFalse(result.allowStaleDeletion)
        assertEquals(listOf("/root"), result.failedDirs)
        assertEquals(prior, result.updatedSnapshots)
    }

    @Test
    fun `cyclic directory tree terminates cleanly without infinite recursion`() = runBlocking {
        val lister = RemoteDirectoryLister { path ->
            when (path) {
                "/root" -> listOf(
                    dir("root", "/root", mtime = 10L),
                    file("book.cbz", "/root/book.cbz"),
                )
                else -> emptyList()
            }
        }

        val result = SmbIncrementalScanner().scan(rootPath = "/root", lister = lister)

        assertTrue(result.completedCleanly)
        assertTrue(result.allowStaleDeletion)
        assertEquals(listOf("/root/book.cbz"), result.discoveredBooks.map { it.path })
    }

    private suspend fun scanWithSubdirFailure(failure: () -> List<RemoteScanEntry>): SmbScanResult {
        val lister = RemoteDirectoryLister { path ->
            when (path) {
                "/root" -> listOf(
                    file("ok.cbz", "/root/ok.cbz", size = 10),
                    dir("failing", "/root/failing", mtime = 10L),
                    dir("good", "/root/good", mtime = 20L),
                )
                "/root/failing" -> failure()
                "/root/good" -> listOf(file("chapter.cbz", "/root/good/chapter.cbz", size = 20))
                else -> emptyList()
            }
        }
        return SmbIncrementalScanner().scan(rootPath = "/root", lister = lister)
    }
}
