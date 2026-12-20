package com.absolutex.remote.offline

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class SparseOfflinePromoterTest {

    @get:Rule val temp = TemporaryFolder()

    private fun destination(name: String = "book.cbz"): File = File(temp.root, name)

    private fun writeSparseAndBits(
        stem: String,
        totalSize: Long,
        blockSize: Int,
        presentBlocks: Set<Int>,
    ): Pair<File, File> {
        val sparse = File(temp.root, "$stem.sparse")
        val bits = File(temp.root, "$stem.bits")
        val numBlocks = SparseBitsCodec.blockCount(totalSize, blockSize)
        val bitmap = ByteArray(SparseBitsCodec.bitmapByteLen(numBlocks))

        RandomAccessFile(sparse, "rw").use { raf ->
            raf.setLength(totalSize)
            for (blockIdx in presentBlocks) {
                val offset = blockIdx.toLong() * blockSize.toLong()
                val len = minOf(blockSize.toLong(), totalSize - offset).toInt()
                raf.seek(offset)
                raf.write(expectedBytes(len, from = offset))
                SparseBitsCodec.setBit(bitmap, blockIdx)
            }
        }
        bits.writeBytes(SparseBitsCodec.encode(blockSize, totalSize, bitmap))
        return sparse to bits
    }

    @Test fun `promotes 50 percent cached L2 sparse file fetching only missing bytes`() {
        val blockSize = 1024
        val totalSize = 8 * blockSize.toLong() // 8 full blocks
        val cachedBlocks = setOf(0, 2, 4, 6)   // exactly 50%
        val expectedCachedBytes = 4L * blockSize
        val expectedMissingBytes = totalSize - expectedCachedBytes

        val (sparse, bits) = writeSparseAndBits("half", totalSize, blockSize, cachedBlocks)
        val source = FakeSource(totalSize)
        val out = destination("half.cbz")

        val result = SparseOfflinePromoter().promote(source, out, sparse, bits)

        assertTrue("got $result", result is SparsePromoteResult.Complete)
        val complete = result as SparsePromoteResult.Complete
        assertFalse(complete.fellBackToFullCopy)
        assertEquals(expectedCachedBytes, complete.bytesReusedFromCache)
        assertEquals(expectedMissingBytes, complete.bytesFetched)
        assertEquals(expectedMissingBytes, source.bytesRead)
        assertEquals(totalSize, out.length())
        assertArrayEquals(expectedBytes(totalSize.toInt()), out.readBytes())
    }

    @Test fun `handles partial tail block cleanly when promoting`() {
        val blockSize = 1024
        val totalSize = 4 * blockSize.toLong() + 300L
        val cachedBlocks = setOf(0, 2, 4) // block 4 is 300 bytes
        val expectedCachedBytes = 2L * blockSize + 300L
        val expectedMissingBytes = totalSize - expectedCachedBytes

        val (sparse, bits) = writeSparseAndBits("tail", totalSize, blockSize, cachedBlocks)
        val source = FakeSource(totalSize)
        val out = destination("tail.cbz")

        val result = SparseOfflinePromoter().promote(source, out, sparse, bits) as SparsePromoteResult.Complete
        assertFalse(result.fellBackToFullCopy)
        assertEquals(expectedCachedBytes, result.bytesReusedFromCache)
        assertEquals(expectedMissingBytes, result.bytesFetched)
        assertEquals(expectedMissingBytes, source.bytesRead)
        assertArrayEquals(expectedBytes(totalSize.toInt()), out.readBytes())
    }

    @Test fun `fails closed to full download when bits CRC32C is corrupted`() {
        val blockSize = 1024
        val totalSize = 6 * blockSize.toLong()
        val (sparse, bits) = writeSparseAndBits("corrupt", totalSize, blockSize, setOf(0, 1, 2))

        // Corrupt the stored bitmap byte so CRC32C fails.
        val raw = bits.readBytes()
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        bits.writeBytes(raw)

        // Zero out sparse file bytes to guarantee any accidental reuse produces 0x00 corruption.
        RandomAccessFile(sparse, "rw").use { raf ->
            raf.seek(0)
            raf.write(ByteArray(totalSize.toInt()))
        }

        val source = FakeSource(totalSize)
        val out = destination("corrupt.cbz")

        val result = SparseOfflinePromoter().promote(source, out, sparse, bits) as SparsePromoteResult.Complete
        assertTrue(result.fellBackToFullCopy)
        assertEquals(0L, result.bytesReusedFromCache)
        assertEquals(totalSize, result.bytesFetched)
        assertEquals(totalSize, source.bytesRead)
        assertArrayEquals(expectedBytes(totalSize.toInt()), out.readBytes())
    }

    @Test fun `fails closed when bits file is missing or file size mismatches`() {
        val blockSize = 1024
        val totalSize = 4 * blockSize.toLong()
        val (sparse, bits) = writeSparseAndBits("mismatch", totalSize, blockSize, setOf(0, 1))

        // Missing .bits
        val source1 = FakeSource(totalSize)
        val out1 = destination("missing-bits.cbz")
        val res1 = SparseOfflinePromoter().promote(source1, out1, sparse, bitsFile = null) as SparsePromoteResult.Complete
        assertTrue(res1.fellBackToFullCopy)
        assertEquals(totalSize, source1.bytesRead)
        assertArrayEquals(expectedBytes(totalSize.toInt()), out1.readBytes())

        // Wrong file_size in .bits
        val source2 = FakeSource(totalSize + 512L)
        val out2 = destination("wrong-size.cbz")
        val res2 = SparseOfflinePromoter().promote(source2, out2, sparse, bits) as SparsePromoteResult.Complete
        assertTrue(res2.fellBackToFullCopy)
        assertEquals(totalSize + 512L, source2.bytesRead)
        assertArrayEquals(expectedBytes((totalSize + 512L).toInt()), out2.readBytes())
    }

    @Test fun `fully cached L2 sparse file promotes with zero network traffic`() {
        val blockSize = 1024
        val totalSize = 4 * blockSize.toLong()
        val (sparse, bits) = writeSparseAndBits("full", totalSize, blockSize, setOf(0, 1, 2, 3))
        val out = destination("full.cbz")

        val result = SparseOfflinePromoter().promote(ForbiddenSource(totalSize), out, sparse, bits)
        val complete = result as SparsePromoteResult.Complete
        assertFalse(complete.fellBackToFullCopy)
        assertEquals(totalSize, complete.bytesReusedFromCache)
        assertEquals(0L, complete.bytesFetched)
        assertArrayEquals(expectedBytes(totalSize.toInt()), out.readBytes())
    }

    @Test fun `cancelling during promotion leaves destination absent`() {
        val blockSize = 1024
        val totalSize = 6 * blockSize.toLong()
        val (sparse, bits) = writeSparseAndBits("cancel", totalSize, blockSize, setOf(0, 2))
        val out = destination("cancel.cbz")
        var checks = 0

        val result = SparseOfflinePromoter().promote(
            source = FakeSource(totalSize),
            destination = out,
            sparseFile = sparse,
            bitsFile = bits,
            cancelled = { checks++ >= 2 },
        )

        assertTrue("got $result", result is SparsePromoteResult.Cancelled)
        assertFalse(out.exists())
    }
}
