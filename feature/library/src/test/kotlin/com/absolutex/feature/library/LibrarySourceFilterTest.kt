package com.absolutex.feature.library

import com.absolutex.core.scan.SortKey
import com.absolutex.core.ui.AbsxSignalKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun hybridBook(
    path: String,
    displayName: String = path.substringAfterLast('/'),
    sourceType: String = SOURCE_TYPE_LOCAL,
    serverId: String? = null,
    offlineStatus: String = OFFLINE_STATUS_NONE,
    currentPage: Int? = null,
    pageCount: Int? = 20,
    lastReadAt: Long? = null,
    format: String = "cbz",
    isFavorite: Boolean = false,
) = LibraryBookUi(
    path = path,
    displayName = displayName,
    originalFilename = path.substringAfterLast('/'),
    series = null,
    sizeBytes = 1_024L,
    lastModified = 1_000L,
    addedAt = 1_000L,
    pageCount = pageCount,
    currentPage = currentPage,
    isFavorite = isFavorite,
    format = format,
    lastReadAt = lastReadAt,
    sourceType = sourceType,
    serverId = serverId,
    offlineStatus = offlineStatus,
)

class LibrarySourceFilterTest {

    private val localBook = hybridBook("/local/a.cbz", sourceType = SOURCE_TYPE_LOCAL)
    private val localOffline = hybridBook(
        "/local/b.cbz",
        sourceType = SOURCE_TYPE_LOCAL,
        offlineStatus = OFFLINE_STATUS_READY,
    )
    private val nas1Online = hybridBook(
        "absolutex-remote://nas-1/c.cbz",
        sourceType = SOURCE_TYPE_SMB,
        serverId = "nas-1",
    )
    private val nas1Downloading = hybridBook(
        "absolutex-remote://nas-1/d.cbz",
        sourceType = SOURCE_TYPE_SMB,
        serverId = "nas-1",
        offlineStatus = OFFLINE_STATUS_DOWNLOADING,
    )
    private val nas2Offline = hybridBook(
        "absolutex-remote://nas-2/e.cbz",
        sourceType = SOURCE_TYPE_SMB,
        serverId = "nas-2",
        offlineStatus = OFFLINE_STATUS_READY,
    )
    private val nasNoServerId = hybridBook(
        "absolutex-remote://unknown/f.cbz",
        sourceType = SOURCE_TYPE_SMB,
        serverId = null,
    )
    private val all = listOf(localBook, localOffline, nas1Online, nas1Downloading, nas2Offline, nasNoServerId)

    @Test fun `all filter keeps every book`() {
        assertEquals(all, all.filterBySource(LibrarySourceFilter.All))
    }

    @Test fun `local filter keeps only local books regardless of offline status`() {
        val result = all.filterBySource(LibrarySourceFilter.Local)
        assertEquals(listOf(localBook, localOffline), result)
    }

    @Test fun `nas filter keeps only matching serverId SMB books`() {
        val result = all.filterBySource(LibrarySourceFilter.Nas("nas-1", "Home NAS"))
        assertEquals(listOf(nas1Online, nas1Downloading), result)
        assertEquals(listOf(nas2Offline), all.filterBySource(LibrarySourceFilter.Nas("nas-2", "Studio")))
        assertTrue(all.filterBySource(LibrarySourceFilter.Nas("missing", "Missing")).isEmpty())
    }

    @Test fun `offline ready filter keeps only READY books and excludes DOWNLOADING`() {
        val result = all.filterBySource(LibrarySourceFilter.OfflineReady)
        assertEquals(listOf(localOffline, nas2Offline), result)
    }

    @Test fun `availableNasFilters deduplicates, ignores blank ids, and sorts naturally`() {
        val books = listOf(
            hybridBook("absolutex-remote://nas-10/a.cbz", sourceType = SOURCE_TYPE_SMB, serverId = "nas-10"),
            hybridBook("absolutex-remote://nas-2/b.cbz", sourceType = SOURCE_TYPE_SMB, serverId = "nas-2"),
            hybridBook("absolutex-remote://nas-2/c.cbz", sourceType = SOURCE_TYPE_SMB, serverId = "nas-2"),
            hybridBook("absolutex-remote://blank/d.cbz", sourceType = SOURCE_TYPE_SMB, serverId = "  "),
            hybridBook("absolutex-remote://null/e.cbz", sourceType = SOURCE_TYPE_SMB, serverId = null),
            hybridBook("/local/f.cbz", sourceType = SOURCE_TYPE_LOCAL, serverId = "ignored"),
        )
        assertEquals(
            listOf(
                LibrarySourceFilter.Nas("nas-2", "nas-2"),
                LibrarySourceFilter.Nas("nas-10", "nas-10"),
            ),
            books.availableNasFilters(),
        )
    }

    @Test fun `sourceSignal prioritizes offline ready over downloading over smb`() {
        assertNull(localBook.sourceSignal())
        assertEquals(AbsxSignalKind.OFFLINE_READY, localOffline.sourceSignal())
        assertEquals(AbsxSignalKind.ONLINE, nas1Online.sourceSignal())
        assertEquals(AbsxSignalKind.CACHING, nas1Downloading.sourceSignal())
        assertEquals(AbsxSignalKind.OFFLINE_READY, nas2Offline.sourceSignal())
    }

    @Test fun `toHeroItems mixes local and SMB in-progress books newest first`() {
        val unread = hybridBook("/local/unread.cbz", currentPage = null, lastReadAt = 9_999L)
        val finished = hybridBook("/local/done.cbz", currentPage = 19, pageCount = 20, lastReadAt = 9_999L)
        val localActive = hybridBook(
            "/local/active.cbz",
            displayName = "Local Comic",
            currentPage = 4,
            pageCount = 10,
            lastReadAt = 200L,
        )
        val smbActive = hybridBook(
            "absolutex-remote://nas-1/active.cbz",
            displayName = "SMB Comic",
            sourceType = SOURCE_TYPE_SMB,
            serverId = "nas-1",
            currentPage = 9,
            pageCount = 20,
            lastReadAt = 500L,
        )
        val smbOfflineDoc = hybridBook(
            "absolutex-remote://nas-2/guide.pdf",
            displayName = "PDF Guide",
            format = "pdf",
            sourceType = SOURCE_TYPE_SMB,
            serverId = "nas-2",
            offlineStatus = OFFLINE_STATUS_READY,
            currentPage = 0,
            pageCount = null,
            lastReadAt = 300L,
        )

        val heroes = listOf(unread, finished, localActive, smbActive, smbOfflineDoc).toHeroItems()
        assertEquals(listOf(smbActive.path, smbOfflineDoc.path, localActive.path), heroes.map { it.id })
        assertEquals(0.5f, heroes[0].progressFraction, 1e-6f)
        assertEquals(AbsxSignalKind.ONLINE, heroes[0].signal)
        assertEquals("50% · SMB", heroes[0].subtitle)

        assertEquals(0f, heroes[1].progressFraction, 1e-6f)
        assertEquals(AbsxSignalKind.OFFLINE_READY, heroes[1].signal)
        assertEquals("READY", heroes[1].subtitle)

        assertEquals(0.5f, heroes[2].progressFraction, 1e-6f)
        assertNull(heroes[2].signal)
        assertEquals("50% · LOCAL", heroes[2].subtitle)
    }

    @Test fun `toHeroItems respects limit and handles empty list`() {
        assertTrue(emptyList<LibraryBookUi>().toHeroItems().isEmpty())
        val many = (1..5).map { i ->
            hybridBook("/local/$i.cbz", currentPage = 1, pageCount = 10, lastReadAt = i.toLong())
        }
        assertEquals(2, many.toHeroItems(limit = 2).size)
        assertEquals(0, many.toHeroItems(limit = 0).size)
        assertEquals(0, many.toHeroItems(limit = -3).size)
    }

    @Test fun `deterministicGlowColor is stable for the same seed`() {
        val seed = "absolutex-remote://nas-1/manga/akira.cbz"
        assertEquals(deterministicGlowColor(seed), deterministicGlowColor(seed))
    }

    @Test fun `recomputed applies sourceFilter together with section and query`() {
        val base = LibraryUiState.Initial.copy(
            loading = false,
            allBooks = all,
            section = HomeSection.COMICS,
            sort = SortSpec(SortKey.NAME, ascending = true),
            sourceFilter = LibrarySourceFilter.Nas("nas-1", "nas-1"),
        ).recomputed()

        assertEquals(listOf(nas1Online, nas1Downloading), base.visibleBooks)
        assertEquals(
            listOf(
                LibrarySourceFilter.Nas("nas-1", "nas-1"),
                LibrarySourceFilter.Nas("nas-2", "nas-2"),
            ),
            base.nasFilters,
        )

        val offlineSearch = base.copy(
            sourceFilter = LibrarySourceFilter.OfflineReady,
            query = "e.cbz",
        ).recomputed()
        assertEquals(listOf(localOffline, nas2Offline), offlineSearch.visibleBooks)

        val emptyFilter = base.copy(
            sourceFilter = LibrarySourceFilter.Nas("none", "None"),
            query = "",
        ).recomputed()
        assertTrue(emptyFilter.visibleBooks.isEmpty())
        assertEquals(LibraryEmptyReason.SECTION_EMPTY, emptyFilter.emptyReason)
    }
}
