package com.absolutex.core.vfs

import com.absolutex.remote.core.RangeTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SparseCachedVfsStreamTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeTransport(
        val data: ByteArray,
        private val delayMs: Long = 0L,
        private val logicalSize: Long = data.size.toLong(),
    ) : RangeTransport {
        val calls = AtomicInteger(0)
        val bytes = AtomicLong(0L)

        override fun sizeBytes(): Long = logicalSize

        override fun readAt(offset: Long, length: Int): ByteArray {
            if (delayMs > 0L) Thread.sleep(delayMs)
            calls.incrementAndGet()
            bytes.addAndGet(length.toLong())
            val start = offset.toInt()
            return data.copyOfRange(start, start + length)
        }
    }

    private fun patternedBytes(size: Int): ByteArray =
        ByteArray(size) { i -> ((i * 31 + 17) and 0xFF).toByte() }

    @Test
    fun singleFlightCoalescesConcurrentBlockReads() {
        val blockSize = SparseCachedVfsStream.DEFAULT_BLOCK_SIZE
        val data = patternedBytes(blockSize * 2)
        val transport = FakeTransport(data, delayMs = 40L)
        SparseCachedVfsStream(transport).use { stream ->
            val threadCount = 8
            val pool = Executors.newFixedThreadPool(threadCount)
            val startGate = CountDownLatch(1)
            val doneGate = CountDownLatch(threadCount)
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()

            repeat(threadCount) {
                pool.execute {
                    try {
                        startGate.await()
                        val got = stream.preadExact(0L, 4096, VfsPriority.VISIBLE)
                        assertArrayEquals(data.copyOfRange(0, 4096), got)
                    } catch (t: Throwable) {
                        errors.add(t)
                    } finally {
                        doneGate.countDown()
                    }
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(5, TimeUnit.SECONDS))
            pool.shutdown()

            assertTrue("Unexpected errors: $errors", errors.isEmpty())
            assertEquals("Concurrent reads must coalesce to 1 fetch", 1, transport.calls.get())
            assertTrue(stream.isRangeCached(0L, 4096))
            val m = stream.metrics()
            assertEquals(blockSize.toLong(), m.netFetchedBytes)
            assertTrue(m.l1HitBytes > 0L)
        }
    }

    @Test
    fun headerPriorityUses64kSubBlockWithout512kAmplification() {
        val blockSize = SparseCachedVfsStream.DEFAULT_BLOCK_SIZE
        val subSize = SparseCachedVfsStream.DEFAULT_HEADER_SUB_BLOCK_SIZE
        val data = patternedBytes(blockSize * 2)
        val transport = FakeTransport(data)

        SparseCachedVfsStream(transport).use { stream ->
            val hdr = stream.preadExact(128L, 4096, VfsPriority.HEADER)
            assertArrayEquals(data.copyOfRange(128, 128 + 4096), hdr)
            assertEquals(1, transport.calls.get())
            assertEquals(subSize.toLong(), transport.bytes.get())
            assertFalse(stream.isRangeCached(0L, blockSize))

            // Second header read inside the same 64 KiB sub-block hits L1.
            val hdr2 = stream.preadExact(4096L, 1024, VfsPriority.HEADER)
            assertArrayEquals(data.copyOfRange(4096, 4096 + 1024), hdr2)
            assertEquals(1, transport.calls.get())
        }
    }

    @Test
    fun crashSafetyUncommittedHoleAndCorruptBitsFailClosed() {
        val cacheDir = tempFolder.newFolder("crash-l2")
        val blockSize = SparseCachedVfsStream.DEFAULT_BLOCK_SIZE
        val data = patternedBytes(blockSize * 2)
        val key = "book-crash"

        // 1. Fetch & commit block 0.
        SparseCachedVfsStream(FakeTransport(data), cacheDir, key).use { stream ->
            val b0 = stream.preadExact(0L, 1024, VfsPriority.VISIBLE)
            assertArrayEquals(data.copyOfRange(0, 1024), b0)
            assertEquals(blockSize.toLong(), stream.physicalL2Bytes())
        }

        // 2. Simulate crash: dirty block 1 written to `.sparse` without committing `.bits`.
        val sparseFile = File(cacheDir, "$key.sparse")
        val bitsFile = File(cacheDir, "$key.bits")
        RandomAccessFile(sparseFile, "rw").use { raf ->
            raf.seek(blockSize.toLong())
            raf.write(ByteArray(32) { 0xAA.toByte() })
        }

        // Reopen: block 0 hits L2, block 1 MUST refetch (never read 0xAA / 0x00 hole).
        val t2 = FakeTransport(data)
        SparseCachedVfsStream(t2, cacheDir, key).use { stream ->
            val b0 = stream.preadExact(0L, 1024, VfsPriority.VISIBLE)
            assertArrayEquals(data.copyOfRange(0, 1024), b0)
            assertEquals(0, t2.calls.get())

            val b1 = stream.preadExact(blockSize.toLong(), 1024, VfsPriority.VISIBLE)
            assertArrayEquals(data.copyOfRange(blockSize, blockSize + 1024), b1)
            assertEquals(1, t2.calls.get())
        }

        // 3. Corrupt `.bits` CRC -> reopen MUST fail closed and refetch block 0.
        val rawBits = bitsFile.readBytes()
        rawBits[rawBits.lastIndex] = (rawBits[rawBits.lastIndex].toInt() xor 0xFF).toByte()
        bitsFile.writeBytes(rawBits)

        val t3 = FakeTransport(data)
        SparseCachedVfsStream(t3, cacheDir, key).use { stream ->
            val b0 = stream.preadExact(0L, 1024, VfsPriority.VISIBLE)
            assertArrayEquals(data.copyOfRange(0, 1024), b0)
            assertEquals(1, t3.calls.get())
        }
    }

    @Test
    fun physicalQuotaCountsPopcountAndEvictsLruBooks() {
        val cacheDir = tempFolder.newFolder("quota-l2")
        val blockSize = SparseCachedVfsStream.DEFAULT_BLOCK_SIZE
        val data = patternedBytes(blockSize * 2)
        val logicalSize = blockSize.toLong() * 200L // 100 MiB logical file
        val quota = blockSize.toLong() * 2L

        SparseCachedVfsStream(
            FakeTransport(data, logicalSize = logicalSize),
            cacheDir,
            "book-a",
            l2MaxBytes = quota,
        ).use { s ->
            s.preadExact(0L, 64, VfsPriority.VISIBLE)
            assertEquals(blockSize.toLong(), s.physicalL2Bytes())
        }
        Thread.sleep(25L)
        SparseCachedVfsStream(
            FakeTransport(data, logicalSize = logicalSize),
            cacheDir,
            "book-b",
            l2MaxBytes = quota,
        ).use { s ->
            s.preadExact(0L, 64, VfsPriority.VISIBLE)
        }
        Thread.sleep(25L)
        SparseCachedVfsStream(
            FakeTransport(data, logicalSize = logicalSize),
            cacheDir,
            "book-c",
            l2MaxBytes = quota,
        ).use { s ->
            s.preadExact(0L, 64, VfsPriority.VISIBLE)
        }

        assertFalse(File(cacheDir, "book-a.bits").exists())
        assertFalse(File(cacheDir, "book-a.sparse").exists())
        assertTrue(File(cacheDir, "book-b.bits").exists())
        assertTrue(File(cacheDir, "book-c.bits").exists())
        assertEquals(quota, SparseBitsFormat.totalPhysicalBytes(cacheDir))
    }
}
