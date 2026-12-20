package com.inkvault.feature.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Phase 5 issues:
 * - #50 Pinned SMB folder shortcuts on Home
 * - #51 Unified Favorites supporting both books and remote SMB directories
 * - #54 Removal of Documents top-level tab and unified PDF library membership
 */
class Phase5LibraryTest {

    private fun book(
        path: String,
        format: String = "cbz",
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
    )

    private val remoteFav = FavoriteFolderUi(
        serverId = "nas-1",
        serverLabel = "Home NAS",
        path = "ACG/Manga",
        displayName = "Manga",
        addedAtMs = 1_000L,
    )

    @Test
    fun `home sections contain exactly Comics, Recent, and Favorites (#54)`() {
        assertEquals(
            listOf(HomeSection.COMICS, HomeSection.RECENT, HomeSection.FAVORITES),
            HomeSection.entries,
        )
    }

    @Test
    fun `pdfs appear in Comics section alongside archives with progress (#54)`() {
        val pdf = book("/docs/artbook.pdf", format = "pdf", currentPage = 4, pageCount = 100)
        val cbz = book("/comics/vol1.cbz", format = "cbz", currentPage = null, pageCount = 50)
        val state = LibraryUiState.Initial.copy(
            loading = false,
            allBooks = listOf(pdf, cbz),
            section = HomeSection.COMICS,
        ).recomputed()

        assertEquals(2, state.visibleBooks.size)
        assertTrue(state.visibleBooks.any { it.path == pdf.path })
        assertTrue(pdf.showCover)
        assertEquals(0.05f, pdf.progressFraction ?: 0f, 0.001f)
    }

    @Test
    fun `empty favorites hides library controls and reports section empty (#51)`() {
        val state = LibraryUiState.Initial.copy(
            loading = false,
            allBooks = listOf(book("/comics/a.cbz", isFavorite = false)),
            section = HomeSection.FAVORITES,
            favoriteFolders = emptyList(),
        ).recomputed()

        assertTrue(state.isFavoritesEmpty)
        assertFalse(state.showLibraryControls)
        assertFalse(state.showFavoriteTypeFilterRow)
        assertEquals(LibraryEmptyReason.SECTION_EMPTY, state.emptyReason)
    }

    @Test
    fun `favorites with only remote folders is not empty and hides redundant type filter (#51)`() {
        val state = LibraryUiState.Initial.copy(
            loading = false,
            allBooks = listOf(book("/comics/a.cbz", isFavorite = false)),
            section = HomeSection.FAVORITES,
            favoriteFolders = listOf(remoteFav),
        ).recomputed()

        assertFalse(state.isFavoritesEmpty)
        assertTrue(state.showLibraryControls)
        assertFalse(state.showFavoriteTypeFilterRow)
        assertEquals(LibraryEmptyReason.NONE, state.emptyReason)
    }

    @Test
    fun `favorites with both books and remote folders shows type filter row (#51)`() {
        val state = LibraryUiState.Initial.copy(
            loading = false,
            allBooks = listOf(book("/comics/fav.cbz", isFavorite = true)),
            section = HomeSection.FAVORITES,
            favoriteFolders = listOf(remoteFav),
        ).recomputed()

        assertFalse(state.isFavoritesEmpty)
        assertTrue(state.showLibraryControls)
        assertTrue(state.showFavoriteTypeFilterRow)
        assertEquals(LibraryEmptyReason.NONE, state.emptyReason)
    }

    @Test
    fun `pinned folders state respects showPinnedFolders preference (#50)`() {
        val pinned = PinnedFolderUi(
            serverId = "nas-1",
            serverLabel = "Home NAS",
            path = "ACG/New",
            displayName = "New Releases",
            isMounted = true,
        )
        val enabled = LibraryUiState.Initial.copy(
            loading = false,
            showPinnedFolders = true,
            pinnedFolders = listOf(pinned),
        )
        val disabled = enabled.copy(showPinnedFolders = false)

        assertTrue(enabled.showPinnedFolders && enabled.pinnedFolders.isNotEmpty())
        assertFalse(disabled.showPinnedFolders)
    }
}
