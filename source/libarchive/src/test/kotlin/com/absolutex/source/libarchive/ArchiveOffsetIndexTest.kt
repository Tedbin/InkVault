package com.absolutex.source.libarchive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class ArchiveOffsetIndexTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun roundTripPersistencePreservesEntriesAndFlags() {
        val entries = listOf(
            ArchiveOffsetEntry(ordinal = 0, headerOffset = 0L, packSize = 123_456L, isSolid = false),
            ArchiveOffsetEntry(ordinal = 1, headerOffset = 123_520L, packSize = -1L, isSolid = false),
            ArchiveOffsetEntry(ordinal = 2, headerOffset = 400_000L, packSize = 8_192L, isSolid = true),
            ArchiveOffsetEntry(ordinal = 199, headerOffset = 987_654_321L, packSize = 512L, isSolid = false),
        )
        val index = ArchiveOffsetIndex(fileSize = 1_000_000_000L, mtimeMs = 1_700_000_000_000L, entries = entries)
        val file = File(tempFolder.root, "nested/index.abxi")

        index.writeTo(file)
        assertTrue(file.isFile)

        val loaded = ArchiveOffsetIndex.readFrom(
            file = file,
            expectedFileSize = 1_000_000_000L,
            expectedMtimeMs = 1_700_000_000_000L,
        )
        assertNotNull(loaded)
        assertEquals(index, loaded)
        assertEquals(4, loaded!!.size)
        assertEquals(123_520L, loaded[1]?.headerOffset)
        assertEquals(-1L, loaded[1]?.packSize)
        assertTrue(loaded[2]!!.isSolid)
        assertFalse(loaded[0]!!.isSolid)
        assertNull(loaded.entryFor(99))
    }

    @Test
    fun invalidatesOnFileSizeOrMtimeMismatch() {
        val index = ArchiveOffsetIndex(
            fileSize = 4096L,
            mtimeMs = 1_700_000_123L,
            entries = listOf(ArchiveOffsetEntry(0, 0L, 100L, false)),
        )
        val file = File(tempFolder.root, "book.abxi")
        index.writeTo(file)

        assertNull(ArchiveOffsetIndex.readFrom(file, expectedFileSize = 4097L, expectedMtimeMs = 1_700_000_123L))
        assertNull(ArchiveOffsetIndex.readFrom(file, expectedFileSize = 4096L, expectedMtimeMs = 1_700_000_124L))
        assertNotNull(ArchiveOffsetIndex.readFrom(file, expectedFileSize = 4096L, expectedMtimeMs = 1_700_000_123L))
    }

    @Test
    fun rejectsCorruptChecksumTruncatedAndBadMagic() {
        val index = ArchiveOffsetIndex(
            fileSize = 1000L,
            mtimeMs = 2000L,
            entries = listOf(
                ArchiveOffsetEntry(0, 0L, 50L, false),
                ArchiveOffsetEntry(1, 512L, 75L, true),
            ),
        )
        val bytes = ByteArrayOutputStream().also { index.writeTo(it) }.toByteArray()

        // Valid baseline
        assertEquals(index, ArchiveOffsetIndex.readFrom(bytes.inputStream()))

        // Corrupted payload byte -> CRC mismatch
        val flipped = bytes.copyOf().apply { this[bytes.size / 2] = (this[bytes.size / 2].toInt() xor 0xFF).toByte() }
        val corruptFile = File(tempFolder.root, "corrupt.abxi").apply { writeBytes(flipped) }
        assertNull(ArchiveOffsetIndex.readFrom(corruptFile, 1000L, 2000L))

        // Truncated file
        val truncatedFile = File(tempFolder.root, "truncated.abxi").apply {
            writeBytes(bytes.copyOf(bytes.size - 3))
        }
        assertNull(ArchiveOffsetIndex.readFrom(truncatedFile, 1000L, 2000L))

        // Bad magic
        val badMagic = bytes.copyOf().apply { this[0] = 'X'.code.toByte() }
        val badMagicFile = File(tempFolder.root, "badmagic.abxi").apply { writeBytes(badMagic) }
        assertNull(ArchiveOffsetIndex.readFrom(badMagicFile, 1000L, 2000L))

        // Missing file
        assertNull(ArchiveOffsetIndex.readFrom(File(tempFolder.root, "missing.abxi"), 1000L, 2000L))
    }

    @Test
    fun emptyIndexRoundTripsCleanly() {
        val index = ArchiveOffsetIndex(fileSize = 0L, mtimeMs = 0L, entries = emptyList())
        val file = File(tempFolder.root, "empty.abxi")
        index.writeTo(file)

        val loaded = ArchiveOffsetIndex.readFrom(file, 0L, 0L)
        assertNotNull(loaded)
        assertEquals(0, loaded!!.size)
        assertTrue(loaded.isValidFor(0L, 0L))
    }

    @Test
    fun overwriteLeavesNoTempFilesBehind() {
        val file = File(tempFolder.root, "state.abxi")
        ArchiveOffsetIndex(10L, 1L, listOf(ArchiveOffsetEntry(0, 0L, 10L))).writeTo(file)
        ArchiveOffsetIndex(20L, 2L, listOf(ArchiveOffsetEntry(0, 0L, 20L))).writeTo(file)

        val loaded = ArchiveOffsetIndex.readFrom(file, 20L, 2L)
        assertNotNull(loaded)
        assertEquals(20L, loaded!![0]?.packSize)
        assertEquals(listOf("state.abxi"), tempFolder.root.list()?.sorted())
    }
}
