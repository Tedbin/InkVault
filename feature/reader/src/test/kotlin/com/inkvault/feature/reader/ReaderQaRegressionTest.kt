package com.inkvault.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderQaRegressionTest {

    @Test
    fun `resolveReaderBackAction enforces panel then chrome then exit priority`() {
        assertEquals(
            ReaderBackAction.CLOSE_PANEL,
            resolveReaderBackAction(activePanelOpen = true, chromeVisible = true),
        )
        assertEquals(
            ReaderBackAction.HIDE_CHROME,
            resolveReaderBackAction(activePanelOpen = false, chromeVisible = true),
        )
        assertEquals(
            ReaderBackAction.EXIT_READER,
            resolveReaderBackAction(activePanelOpen = false, chromeVisible = false),
        )
    }

    @Test
    fun `parseJumpPageInput converts valid 1-based page numbers and rejects out-of-range input`() {
        assertEquals(0, parseJumpPageInput("1", 265))
        assertEquals(179, parseJumpPageInput("180", 265))
        assertEquals(264, parseJumpPageInput("265", 265))
        assertNull(parseJumpPageInput("0", 265))
        assertNull(parseJumpPageInput("266", 265))
        assertNull(parseJumpPageInput("", 265))
        assertNull(parseJumpPageInput("abc", 265))
    }

    @Test
    fun `isRemoteBookPath identifies inkvault-remote URIs for SMB cover extraction`() {
        assertTrue(isRemoteBookPath("inkvault-remote://4ed2c9be/ACG/01.zip"))
        assertFalse(isRemoteBookPath("content://com.android.externalstorage/book.cbz"))
        assertFalse(isRemoteBookPath("/storage/emulated/0/Comics/01.cbz"))
    }
}
