package com.absolutex.remote.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Cover fetching through the backend seam: the grid passes (serverId, path) and never touches
 * a Uri. Transports are in-memory fakes here; the archive parsing, hostile-entry refusal and
 * session ownership are all real.
 */
class RemoteCoversTest {

    private fun archive(): ByteArray =
        ZipBytes.cbz(
            "cover.jpg" to ZipBytes.pageBytes(3, 2048),
            "page02.jpg" to ZipBytes.pageBytes(4, 4096),
        )

    @Test fun `cover resolves through the seam and closes the session`() = runTest {
        val bytes = archive()
        val transport = FakeRangeTransport(bytes)
        var seenServer = ""
        var seenPath = ""
        val fetcher = TransportCoverFetcher { serverId, path ->
            seenServer = serverId
            seenPath = path
            transport
        }
        val cover = fetcher.coverBytes("nas", "/comics/book.cbz")
        assertEquals("/comics/book.cbz", seenPath)
        assertEquals("nas", seenServer)
        assertTrue(cover.contentEquals(ZipBytes.pageBytes(3, 2048)))
        // Whoever opens the book owns the transport: the grid must not leak a session per cell.
        assertEquals(1, transport.closes)
    }

    @Test fun `non-zip degrades to a download verdict, never bytes`() = runTest {
        val bytes = ByteArray(4096) { 0x41.toByte() }
        val transport = FakeRangeTransport(bytes)
        val fetcher = TransportCoverFetcher { _, _ -> transport }
        try {
            fetcher.coverBytes("nas", "/comics/book.cbr")
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("download") == true)
        }
        assertEquals(1, transport.closes)
    }

    @Test fun `transport failure propagates as IOException`() = runTest {
        val fetcher = TransportCoverFetcher { _, _ -> throw IOException("server down") }
        try {
            fetcher.coverBytes("nas", "/comics/book.cbz")
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("server down") == true)
        }
    }

    @Test fun `empty archive fails with a message, not IndexOutOfBounds`() = runTest {
        // A valid ZIP whose only entry is junk: indexing succeeds with zero pages, so the
        // cover must fail like an unreadable book, not with IndexOutOfBounds.
        val transport = FakeRangeTransport(ZipBytes.cbz("Thumbs.db" to ByteArray(8)))
        val fetcher = TransportCoverFetcher { _, _ -> transport }
        try {
            fetcher.coverBytes("nas", "/comics/empty.cbz")
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("no pages") == true)
        }
        assertEquals(1, transport.closes)
    }

    @Test fun `giant first entry is refused without inflating it`() = runTest {
        // The directory declares a 64 MiB compressed first entry: the fetch must fail on the
        // numbers before its bytes can grow anywhere near that.
        val bytes = archive()
        val central = ZipBytes.u32(bytes, ZipBytes.eocdStart(bytes) + EOCD_CD_OFFSET).toInt()
        ZipBytes.le32(bytes, central + CENTRAL_COMP_SIZE, GIANT_ENTRY_BYTES)
        val transport = FakeRangeTransport(bytes)
        val fetcher = TransportCoverFetcher { _, _ -> transport }
        try {
            fetcher.coverBytes("nas", "/comics/bomb.cbz")
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("too large") == true)
        }
        assertEquals(1, transport.closes)
    }

    @Test fun `caller cap below the cover size refuses the transfer`() = runTest {
        val transport = FakeRangeTransport(archive())
        val fetcher = TransportCoverFetcher { _, _ -> transport }
        try {
            fetcher.coverBytes("nas", "/comics/book.cbz", maxBytes = 16)
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("too large") == true)
        }
        assertEquals(1, transport.closes)
    }

    @Test fun `findCompanionCover respects priority and preserves original casing`() {
        val siblings = listOf("page01.jpg", "POSTER.JPG", "Folder.PNG", "Cover.WEBP")
        assertEquals("Cover.WEBP", TransportCoverFetcher.findCompanionCover(siblings))

        val folderOnly = listOf("vol1.cbz", "poster.jpg", "folder.jpeg")
        assertEquals("folder.jpeg", TransportCoverFetcher.findCompanionCover(folderOnly))

        val posterOnly = listOf("vol1.cbz", "Poster.WebP")
        assertEquals("Poster.WebP", TransportCoverFetcher.findCompanionCover(posterOnly))

        val none = listOf("vol1.cbz", "notes.txt", "cover.txt", "poster.jpeg")
        assertEquals(null, TransportCoverFetcher.findCompanionCover(none))
    }

    @Test fun `resolveCompanionPath handles nested root and bare paths`() {
        val siblings = listOf("vol1.cbz", "COVER.JPG")
        assertEquals("/comics/COVER.JPG", TransportCoverFetcher.resolveCompanionPath("/comics/vol1.cbz", siblings))
        assertEquals("/COVER.JPG", TransportCoverFetcher.resolveCompanionPath("/vol1.cbz", siblings))
        assertEquals("COVER.JPG", TransportCoverFetcher.resolveCompanionPath("vol1.cbz", siblings))
        assertEquals(null, TransportCoverFetcher.resolveCompanionPath("/comics/vol1.cbz", listOf("vol1.cbz")))
    }

    @Test fun `companionCoverBytes reads exact bytes and closes transport`() = runTest {
        val expected = ZipBytes.pageBytes(7, 1024)
        val transport = FakeRangeTransport(expected)
        var seenPath = ""
        val fetcher = TransportCoverFetcher { _, path ->
            seenPath = path
            transport
        }
        val actual = fetcher.companionCoverBytes("nas", "/comics/Cover.jpg")
        assertEquals("/comics/Cover.jpg", seenPath)
        assertTrue(actual.contentEquals(expected))
        assertEquals(1, transport.ranges.size)
        assertEquals(1, transport.closes)
    }

    @Test fun `companionCoverBytes refuses oversized file without reading body`() = runTest {
        val bytes = ZipBytes.pageBytes(9, 2048)
        val transport = FakeRangeTransport(bytes)
        val fetcher = TransportCoverFetcher { _, _ -> transport }
        try {
            fetcher.companionCoverBytes("nas", "/comics/cover.jpg", maxBytes = 128)
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("too large") == true)
        }
        assertEquals(0, transport.ranges.size)
        assertEquals(1, transport.closes)
    }

    @Test fun `companionCoverBytes refuses empty file`() = runTest {
        val transport = FakeRangeTransport(ByteArray(0))
        val fetcher = TransportCoverFetcher { _, _ -> transport }
        try {
            fetcher.companionCoverBytes("nas", "/comics/cover.jpg")
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("empty") == true)
        }
        assertEquals(0, transport.ranges.size)
        assertEquals(1, transport.closes)
    }

    @Test fun `coverBytes fetches only first image range without downloading full book`() = runTest {
        val coverData = ZipBytes.pageBytes(11, 2048)
        // Deterministic incompressible payload (~2 MiB) so reading only the header/CD/cover
        // blocks (two 256 KiB blocks) stays well below half the archive size.
        val rng = java.util.Random(42L)
        val largePage = ByteArray(2 * 1024 * 1024).also(rng::nextBytes)
        val archive = ZipBytes.cbz(
            "001.jpg" to coverData,
            "002.jpg" to largePage,
        )
        val transport = FakeRangeTransport(archive)
        val fetcher = TransportCoverFetcher { _, _ -> transport }

        val cover = fetcher.coverBytes("nas", "/comics/huge.cbz")
        assertTrue(cover.contentEquals(coverData))
        assertTrue(
            "Expected range read well below full archive size (${transport.bytesServed} vs ${archive.size})",
            transport.bytesServed < archive.size / 2,
        )
        assertEquals(1, transport.closes)
    }

    private companion object {
        const val EOCD_CD_OFFSET = 16
        const val CENTRAL_COMP_SIZE = 20
        const val GIANT_ENTRY_BYTES = 64L * 1024 * 1024
    }
}
