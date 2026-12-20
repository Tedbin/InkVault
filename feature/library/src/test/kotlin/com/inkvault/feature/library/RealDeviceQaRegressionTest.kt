package com.inkvault.feature.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealDeviceQaRegressionTest {

    private fun book(
        path: String,
        format: String = "cbz",
        sourceType: String = SOURCE_TYPE_LOCAL,
        serverId: String? = null,
        serverLabel: String? = null,
        isFavorite: Boolean = false,
        currentPage: Int? = null,
        pageCount: Int? = 20,
    ) = LibraryBookUi(
        path = path,
        displayName = path.substringAfterLast('/'),
        originalFilename = path.substringAfterLast('/'),
        series = null,
        sizeBytes = 1024L,
        lastModified = 1000L,
        addedAt = 1000L,
        pageCount = pageCount,
        currentPage = currentPage,
        isFavorite = isFavorite,
        format = format,
        sourceType = sourceType,
        serverId = serverId,
        serverLabel = serverLabel,
    )

    @Test
    fun `availableNasFilters uses human-readable serverLabel and never exposes raw UUID`() {
        val uuid = "4ed2c9be-7ffa-4b21-8241-e9b2343624ff"
        val booksWithLabel = listOf(
            book(
                path = "inkvault-remote://$uuid/01.zip",
                sourceType = SOURCE_TYPE_SMB,
                serverId = uuid,
                serverLabel = "192.168.11.100",
            ),
        )
        val filtersWithLabel = booksWithLabel.availableNasFilters()
        assertEquals(1, filtersWithLabel.size)
        assertEquals("192.168.11.100", filtersWithLabel.single().label)

        val booksWithoutLabel = listOf(
            book("inkvault-remote://$uuid/01.zip", sourceType = SOURCE_TYPE_SMB, serverId = uuid, serverLabel = null),
        )
        val filtersWithoutLabel = booksWithoutLabel.availableNasFilters()
        assertEquals(1, filtersWithoutLabel.size)
        assertEquals("", filtersWithoutLabel.single().label)
    }

    @Test
    fun `resolveServerDisplayName prioritizes custom label then host-share then host`() {
        assertEquals("Home NAS", resolveServerDisplayName("Home NAS", "192.168.1.10", "comics"))
        assertEquals("192.168.1.10/comics", resolveServerDisplayName("", "192.168.1.10", "comics"))
        assertEquals("192.168.1.10", resolveServerDisplayName("", "192.168.1.10", ""))
        assertEquals("", resolveServerDisplayName("  ", " ", ""))
    }

    @Test
    fun `source filter row scopes to active tab and auto-hides on empty or single-source tabs`() {
        val uuid = "4ed2c9be-7ffa-4b21-8241-e9b2343624ff"
        val smbComic = book(
            path = "inkvault-remote://$uuid/01.zip",
            sourceType = SOURCE_TYPE_SMB,
            serverId = uuid,
            serverLabel = "NAS",
        )
        val localComic = book("/books/02.cbz", sourceType = SOURCE_TYPE_LOCAL)

        // Comics tab with two distinct sources (Local + NAS) -> show filter row
        val comicsMixed = LibraryUiState.Initial.copy(
            loading = false,
            allBooks = listOf(smbComic, localComic),
            section = HomeSection.COMICS,
        ).recomputed()
        assertTrue(comicsMixed.showSourceFilterRow)
        assertEquals(2, comicsMixed.sectionBooks.size)

        // Empty Favorites tab -> sectionBooks is empty, filter row hidden (no contradictory counts)
        val emptyFavorites = comicsMixed.copy(section = HomeSection.FAVORITES).recomputed()
        assertTrue(emptyFavorites.sectionBooks.isEmpty())
        assertFalse(emptyFavorites.showSourceFilterRow)

        // Empty Documents tab -> sectionBooks is empty, filter row hidden
        val emptyDocuments = comicsMixed.copy(section = HomeSection.DOCUMENTS).recomputed()
        assertTrue(emptyDocuments.sectionBooks.isEmpty())
        assertFalse(emptyDocuments.showSourceFilterRow)

        // Single-source Comics tab -> auto-hide filter row when All is selected
        val singleSource = LibraryUiState.Initial.copy(
            loading = false,
            allBooks = listOf(smbComic),
            section = HomeSection.COMICS,
        ).recomputed()
        assertFalse(singleSource.showSourceFilterRow)

        // Multi-select active -> hide filter row to reduce header clutter
        val selecting = comicsMixed.toggleSelection(localComic.path)
        assertFalse(selecting.showSourceFilterRow)
    }

    @Test
    fun `stripKnownContainerExtension removes archive suffixes cleanly`() {
        assertEquals("01", RoomLibraryFeed.stripKnownContainerExtension("01.zip"))
        assertEquals("Volume 2", RoomLibraryFeed.stripKnownContainerExtension("Volume 2.cbz"))
        assertEquals("Manual", RoomLibraryFeed.stripKnownContainerExtension("Manual.PDF"))
        assertEquals("Chapter 1.5", RoomLibraryFeed.stripKnownContainerExtension("Chapter 1.5"))
    }

    @Test
    fun `shouldShowContinueStrip collapses for small libraries and multi-select`() {
        assertFalse(shouldShowContinueStrip(HomeSection.COMICS, "", false, visibleCount = 2, seriesOpened = false))
        assertFalse(shouldShowContinueStrip(HomeSection.COMICS, "", false, visibleCount = 4, seriesOpened = false))
        assertTrue(shouldShowContinueStrip(HomeSection.COMICS, "", false, visibleCount = 5, seriesOpened = false))
        assertFalse(shouldShowContinueStrip(HomeSection.COMICS, "", true, visibleCount = 10, seriesOpened = false))
        assertFalse(shouldShowContinueStrip(HomeSection.RECENT, "", false, visibleCount = 10, seriesOpened = false))
    }
}
