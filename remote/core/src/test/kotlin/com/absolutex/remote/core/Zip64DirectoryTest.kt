package com.absolutex.remote.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Tests ZIP64 EOCD Locator, ZIP64 EOCD, and ZIP64 extra field (0x0001) parsing and bounds checks. */
class Zip64DirectoryTest {

    @Test fun `parses synthetic zip64 archive with 64-bit offsets above 4 GiB`() {
        val baseOffset = 5L * 1024 * 1024 * 1024 // 5 GiB
        val uncompSize = 5_000_000_000L
        val compSize = 4_300_000_000L
        val localOffset = 4_500_000_000L

        val cd = buildZip64CdEntry(
            name = "page01.jpg",
            uncompressed = uncompSize,
            compressed = compSize,
            localHeaderOffset = localOffset,
        )
        val tail = buildZip64Tail(
            cd = cd,
            cdOffset = baseOffset,
            totalEntries = 70_000L,
        )
        val totalSize = baseOffset + tail.size
        val entries = ZipDirectory.open(syntheticReader(baseOffset, tail, totalSize), totalSize)

        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("page01.jpg", entry.name)
        assertEquals(uncompSize, entry.uncompressedSize)
        assertEquals(compSize, entry.compressedSize)
        assertEquals(localOffset, entry.localHeaderOffset)
    }

    @Test fun `zip64 sentinel without extra field degrades to IOException`() {
        val cd = buildZip64CdEntry(
            name = "broken.jpg",
            uncompressed = 0xFFFFFFFFL,
            compressed = 100L,
            localHeaderOffset = 0L,
            includeExtra = false,
        )
        val tail = buildZip64Tail(cd = cd, cdOffset = 0L, totalEntries = 1L)
        try {
            ZipDirectory.open(syntheticReader(0L, tail, tail.size.toLong()), tail.size.toLong())
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("zip64") == true)
        }
    }

    @Test fun `zip64 locator claiming multi-disk is rejected`() {
        val cd = buildZip64CdEntry("a.jpg", 10L, 10L, 0L)
        val tail = buildZip64Tail(cd = cd, cdOffset = 0L, totalEntries = 1L, totalDisks = 2)
        try {
            ZipDirectory.open(syntheticReader(0L, tail, tail.size.toLong()), tail.size.toLong())
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("end-of-central-directory") == true)
        }
    }

    @Test fun `zip64 entry overflowing signed Long is rejected`() {
        val cd = buildZip64CdEntry(
            name = "overflow.bin",
            uncompressed = -1L, // 0xFFFFFFFFFFFFFFFF unsigned
            compressed = 10L,
            localHeaderOffset = 0L,
            forceUncompSentinel = true,
        )
        val tail = buildZip64Tail(cd = cd, cdOffset = 0L, totalEntries = 1L)
        try {
            ZipDirectory.open(syntheticReader(0L, tail, tail.size.toLong()), tail.size.toLong())
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message?.contains("signed 64-bit") == true)
        }
    }

    private fun syntheticReader(
        baseOffset: Long,
        tail: ByteArray,
        totalSize: Long,
    ): (Long, Int) -> ByteArray = { offset, length ->
        val end = offset + length
        if (offset < 0 || end > totalSize) {
            throw IOException("read past end: $offset+$length > $totalSize")
        }
        val out = ByteArray(length)
        if (end > baseOffset) {
            val copyStartAbs = maxOf(offset, baseOffset)
            val srcStart = (copyStartAbs - baseOffset).toInt()
            val dstStart = (copyStartAbs - offset).toInt()
            val copyLen = (end - copyStartAbs).toInt()
            tail.copyInto(out, dstStart, srcStart, srcStart + copyLen)
        }
        out
    }

    private fun buildZip64CdEntry(
        name: String,
        uncompressed: Long,
        compressed: Long,
        localHeaderOffset: Long,
        includeExtra: Boolean = true,
        forceUncompSentinel: Boolean = false,
    ): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val needUncomp = forceUncompSentinel || uncompressed >= ZIP64_U32
        val needComp = compressed >= ZIP64_U32
        val needLho = localHeaderOffset >= ZIP64_U32

        val extra = ByteArrayOutputStream()
        if (includeExtra && (needUncomp || needComp || needLho)) {
            val field = ByteArrayOutputStream()
            if (needUncomp) writeLe64(field, uncompressed)
            if (needComp) writeLe64(field, compressed)
            if (needLho) writeLe64(field, localHeaderOffset)
            val fieldBytes = field.toByteArray()
            writeLe16(extra, 0x0001)
            writeLe16(extra, fieldBytes.size)
            extra.write(fieldBytes)
        }
        val extraBytes = extra.toByteArray()

        val out = ByteArrayOutputStream()
        writeLe32(out, 0x02014B50L)
        writeLe16(out, 45)
        writeLe16(out, 45)
        writeLe16(out, 0)
        writeLe16(out, 0)
        writeLe16(out, 0)
        writeLe16(out, 0)
        writeLe32(out, 0L)
        writeLe32(out, if (needComp) ZIP64_U32 else compressed)
        writeLe32(out, if (needUncomp) ZIP64_U32 else uncompressed)
        writeLe16(out, nameBytes.size)
        writeLe16(out, extraBytes.size)
        writeLe16(out, 0)
        writeLe16(out, 0)
        writeLe16(out, 0)
        writeLe32(out, 0L)
        writeLe32(out, if (needLho) ZIP64_U32 else localHeaderOffset)
        out.write(nameBytes)
        out.write(extraBytes)
        return out.toByteArray()
    }

    private fun buildZip64Tail(
        cd: ByteArray,
        cdOffset: Long,
        totalEntries: Long,
        totalDisks: Long = 1L,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(cd)
        val z64EocdOffset = cdOffset + cd.size

        // ZIP64 EOCD (56 bytes)
        writeLe32(out, 0x06064B50L)
        writeLe64(out, 44L)
        writeLe16(out, 45)
        writeLe16(out, 45)
        writeLe32(out, 0L)
        writeLe32(out, 0L)
        writeLe64(out, totalEntries)
        writeLe64(out, totalEntries)
        writeLe64(out, cd.size.toLong())
        writeLe64(out, cdOffset)

        // ZIP64 EOCD Locator (20 bytes)
        writeLe32(out, 0x07064B50L)
        writeLe32(out, 0L)
        writeLe64(out, z64EocdOffset)
        writeLe32(out, totalDisks)

        // Standard EOCD with ZIP64 sentinels (22 bytes)
        writeLe32(out, 0x06054B50L)
        writeLe16(out, 0)
        writeLe16(out, 0)
        writeLe16(out, 0xFFFF)
        writeLe16(out, 0xFFFF)
        writeLe32(out, ZIP64_U32)
        writeLe32(out, ZIP64_U32)
        writeLe16(out, 0)

        return out.toByteArray()
    }

    private fun writeLe16(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun writeLe32(out: ByteArrayOutputStream, value: Long) {
        for (i in 0 until 4) {
            out.write(((value ushr (i * 8)) and 0xFF).toInt())
        }
    }

    private fun writeLe64(out: ByteArrayOutputStream, value: Long) {
        for (i in 0 until 8) {
            out.write(((value ushr (i * 8)) and 0xFF).toInt())
        }
    }

    companion object {
        private const val ZIP64_U32 = 0xFFFFFFFFL
    }
}
