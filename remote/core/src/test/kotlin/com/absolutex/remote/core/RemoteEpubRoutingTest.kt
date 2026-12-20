package com.absolutex.remote.core

import com.absolutex.model.ReadingFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** Tests on-demand remote routing for fixed-layout comic EPUBs vs reflowable text EPUBs. */
class RemoteEpubRoutingTest {

    @Test fun `comic epub opens on demand without downloading whole archive`() = runTest {
        val coverBytes = ZipBytes.pageBytes(0, size = 128 * 1024)
        val page1Bytes = ZipBytes.pageBytes(1, size = 1024 * 1024)
        val page2Bytes = ZipBytes.pageBytes(2, size = 1024 * 1024)

        val containerXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>Remote Manga</dc:title>
              </metadata>
              <manifest>
                <item id="cov" href="images/cover.jpg" media-type="image/jpeg" properties="cover-image"/>
                <item id="p1" href="text/p1.xhtml" media-type="application/xhtml+xml"/>
                <item id="p2" href="text/p2.xhtml" media-type="application/xhtml+xml"/>
                <item id="i1" href="images/001.jpg" media-type="image/jpeg"/>
                <item id="i2" href="images/002.jpg" media-type="image/jpeg"/>
              </manifest>
              <spine page-progression-direction="rtl">
                <itemref idref="p1"/>
                <itemref idref="p2"/>
              </spine>
            </package>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val p1Xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml"><body><img src="../images/001.jpg"/></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val p2Xhtml = """
            <html xmlns="http://www.w3.org/1999/xhtml"><body><img src="../images/002.jpg"/></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val archive = ZipBytes.cbz(
            "META-INF/container.xml" to containerXml,
            "OEBPS/content.opf" to opf,
            "OEBPS/text/p1.xhtml" to p1Xhtml,
            "OEBPS/text/p2.xhtml" to p2Xhtml,
            "OEBPS/images/cover.jpg" to coverBytes,
            "OEBPS/images/001.jpg" to page1Bytes,
            "OEBPS/images/002.jpg" to page2Bytes,
            stored = true,
        )

        val transport = FakeRangeTransport(archive)
        val result = CoreComicSource.open(transport, "remote-manga.epub")
        assertTrue("expected Ready for comic EPUB, got $result", result is RemoteOpenResult.Ready)
        val ready = result as RemoteOpenResult.Ready
        val bytesAfterOpen = transport.bytesServed
        assertTrue(
            "opening comic EPUB must not download the whole archive ($bytesAfterOpen / ${archive.size})",
            bytesAfterOpen < archive.size - page1Bytes.size - page2Bytes.size + 512 * 1024 &&
                bytesAfterOpen < archive.size / 3,
        )

        assertEquals(2, ready.source.pages.size)
        assertEquals("OEBPS/images/001.jpg", ready.source.pages[0].entryName)
        assertEquals("OEBPS/images/002.jpg", ready.source.pages[1].entryName)
        assertEquals(ReadingFlow.RTL, ready.source.comicInfo?.readingFlow)

        val actualCover = ready.source.openCover().use { it.readBytes() }
        assertArrayEquals(coverBytes, actualCover)
        val actualPage1 = ready.source.openPage(0).use { it.readBytes() }
        assertArrayEquals(page1Bytes, actualPage1)
        ready.source.close()
    }

    @Test fun `text epub routes to ReadyTextEpub`() = runTest {
        val containerXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
              <manifest>
                <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine><itemref idref="ch1"/></spine>
            </package>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val ch1 = """
            <html xmlns="http://www.w3.org/1999/xhtml"><body><p>Once upon a time.</p></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val archive = ZipBytes.cbz(
            "META-INF/container.xml" to containerXml,
            "OEBPS/content.opf" to opf,
            "OEBPS/text/ch1.xhtml" to ch1,
            stored = true,
        )

        val result = CoreComicSource.open(FakeRangeTransport(archive), "novel.epub")
        assertTrue("expected ReadyTextEpub, got $result", result is RemoteOpenResult.ReadyTextEpub)
        val textEpub = result as RemoteOpenResult.ReadyTextEpub
        assertEquals("novel.epub", textEpub.displayName)
        assertEquals(archive.size.toLong(), textEpub.sizeBytes)
        textEpub.close()

        val fetcher = TransportCoverFetcher { _, _ -> FakeRangeTransport(archive) }
        try {
            fetcher.coverBytes("srv", "/novel.epub")
            fail("expected IOException for text epub cover")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("text epub") == true)
        }
    }

    @Test fun `malformed epub returns DownloadRequired`() {
        val archive = ZipBytes.cbz("random.txt" to "not an epub".toByteArray())
        val result = CoreComicSource.open(FakeRangeTransport(archive), "broken.epub")
        assertTrue(result is RemoteOpenResult.DownloadRequired)
    }
}
