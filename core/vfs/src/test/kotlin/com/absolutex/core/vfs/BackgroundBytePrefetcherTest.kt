package com.absolutex.core.vfs

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BackgroundBytePrefetcherTest {

    private class RecordingStream(
        override val sizeBytes: Long = 100_000L,
        private val onRead: (offset: Long, length: Int, prio: VfsPriority) -> Unit = { _, _, _ -> },
    ) : VfsStream {
        val reads = CopyOnWriteArrayList<Triple<Long, Int, VfsPriority>>()
        val cancelCalls = AtomicInteger(0)

        override fun preadExact(offset: Long, length: Int, priority: VfsPriority): ByteArray {
            reads.add(Triple(offset, length, priority))
            onRead(offset, length, priority)
            return ByteArray(length)
        }

        override fun cancelPrefetch() {
            cancelCalls.incrementAndGet()
        }

        override fun close() = Unit
    }

    @Test
    fun prefetchesForwardWindowWithoutBarrierBlockingPageNPlus1() {
        val pageNPlus1Ready = CountDownLatch(1)
        val slowPageGate = CountDownLatch(1)
        val stream = RecordingStream(
            onRead = { offset, _, _ ->
                if (offset == 1000L) {
                    pageNPlus1Ready.countDown()
                }
                if (offset == 5000L) {
                    // Simulate slow page N+5; must NOT block N+1 from completing!
                    slowPageGate.await(5, TimeUnit.SECONDS)
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefetcher = BackgroundBytePrefetcher(
                stream = stream,
                scope = scope,
                pageRangeProvider = { idx -> VfsByteRange(idx * 1000L, 500) },
                pageCount = 20,
                windowPages = 10,
                ioDispatcher = Dispatchers.IO,
            )
            prefetcher.onPageVisible(pageIndex = 0, direction = 1)
            assertTrue(
                "Page N+1 must finish without waiting for slow page N+5",
                pageNPlus1Ready.await(2, TimeUnit.SECONDS),
            )
            slowPageGate.countDown()
            prefetcher.close()
        } finally {
            slowPageGate.countDown()
            scope.cancel()
        }
    }

    @Test
    fun directionReversalAndSeekTriggerCancelPrefetch() {
        val firstBatchStarted = CountDownLatch(1)
        val holdFirstBatch = CountDownLatch(1)
        val reversedDone = CountDownLatch(1)
        val stream = RecordingStream(
            onRead = { offset, _, _ ->
                if (offset == 11_000L) {
                    firstBatchStarted.countDown()
                    holdFirstBatch.await(5, TimeUnit.SECONDS)
                }
                if (offset == 9_000L) {
                    reversedDone.countDown()
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefetcher = BackgroundBytePrefetcher(
                stream = stream,
                scope = scope,
                pageRangeProvider = { idx -> VfsByteRange(idx * 1000L, 500) },
                pageCount = 30,
                windowPages = 8,
                ioDispatcher = Dispatchers.IO,
            )

            // Forward from page 10
            prefetcher.onPageVisible(pageIndex = 10, direction = 1)
            assertTrue(firstBatchStarted.await(2, TimeUnit.SECONDS))

            // Reverse direction -> must call cancelPrefetch immediately.
            prefetcher.onPageVisible(pageIndex = 10, direction = -1)
            assertEquals(1, stream.cancelCalls.get())
            holdFirstBatch.countDown()
            assertTrue(reversedDone.await(2, TimeUnit.SECONDS))

            // Seek/jump (|25 - 10| > 1) -> must call cancelPrefetch again.
            prefetcher.onPageVisible(pageIndex = 25, direction = -1)
            assertEquals(2, stream.cancelCalls.get())

            prefetcher.close()
        } finally {
            holdFirstBatch.countDown()
            scope.cancel()
        }
    }
}
