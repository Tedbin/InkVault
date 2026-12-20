package com.inkvault.remote.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebDavOpdsSyncTest {

    @Test
    fun `parses WebDAV PROPFIND multistatus xml and skips self entry`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/comics/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/comics/SeriesA/</d:href>
                <d:propstat><d:prop>
                  <d:displayname>SeriesA</d:displayname>
                  <d:resourcetype><d:collection/></d:resourcetype>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/comics/vol01.cbz</d:href>
                <d:propstat><d:prop>
                  <d:displayname>vol01.cbz</d:displayname>
                  <d:resourcetype/>
                  <d:getcontentlength>1048576</d:getcontentlength>
                </d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        val entries = WebDavClient.parseMultiStatus(xml, requestPath = "/comics/")
        assertEquals(2, entries.size)
        assertTrue(entries[0].isDirectory)
        assertEquals("SeriesA", entries[0].name)
        assertFalse(entries[1].isDirectory)
        assertEquals(1048576L, entries[1].sizeBytes)
    }

    @Test
    fun `parses OPDS 1_2 atom feed with navigation and acquisition entries`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Home Comics</title>
              <entry>
                <id>nav-1</id>
                <title>All Series</title>
                <link rel="subsection" href="/opds/series" type="application/atom+xml;profile=opds-catalog"/>
              </entry>
              <entry>
                <id>book-1</id>
                <title>Volume 01</title>
                <author><name>Author A</name></author>
                <link rel="http://opds-spec.org/acquisition" href="/opds/books/1.cbz" type="application/vnd.comicbook+zip"/>
              </entry>
            </feed>
        """.trimIndent()

        val feed = OpdsClient.parseFeed(xml)
        assertEquals("Home Comics", feed.title)
        assertEquals(2, feed.entries.size)
        assertTrue(feed.entries[0].isNavigation)
        assertEquals("/opds/series", feed.entries[0].subsectionUrl)
        assertFalse(feed.entries[1].isNavigation)
        assertEquals("Author A", feed.entries[1].author)
        assertEquals("/opds/books/1.cbz", feed.entries[1].acquisitionUrl)
    }

    @Test
    fun `WebDAV progress sync round trips json and merges with LWW and bookmark union`() {
        val local = listOf(
            SyncBookState("b1", 10, 100, 1000L, isFavourite = false, bookmarks = listOf(5)),
            SyncBookState("b2", 20, 80, 3000L, isFavourite = true, bookmarks = listOf(12)),
        )
        val remote = listOf(
            SyncBookState("b1", 42, 100, 2000L, isFavourite = true, bookmarks = listOf(30)),
            SyncBookState("b3", 3, 50, 1500L, isFavourite = false, bookmarks = emptyList()),
        )

        val merged = WebDavProgressSync.merge(local, remote)
        val byKey = merged.associateBy { it.bookKey }
        assertEquals(3, byKey.size)
        assertEquals(42, byKey["b1"]!!.pageIndex)
        assertTrue(byKey["b1"]!!.isFavourite)
        assertEquals(listOf(5, 30), byKey["b1"]!!.bookmarks)
        assertEquals(20, byKey["b2"]!!.pageIndex)

        val snapshot = ProgressSyncSnapshot(exportedAtMs = 5000L, deviceId = "dev-1", books = merged)
        val encoded = WebDavProgressSync.encode(snapshot)
        val decoded = WebDavProgressSync.decode(encoded)
        assertNotNull(decoded)
        assertEquals(3, decoded!!.books.size)
        assertEquals(listOf(5, 30), decoded.books.first { it.bookKey == "b1" }.bookmarks)
    }
}
