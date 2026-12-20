package com.absolutex.core.thumbnails

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LifoPermitQueueTest {

    @Test fun `waiters acquire permits in LIFO order`() = runTest {
        val queue = LifoPermitQueue(maxPermits = 1)
        val order = mutableListOf<String>()

        // Hold the sole permit so subsequent callers park on the LIFO stack.
        queue.acquire()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withPermit { order.add("first") }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withPermit { order.add("second") }
        }
        val third = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withPermit { order.add("third") }
        }

        assertEquals(3, queue.waitingCount)
        queue.release()
        first.await()
        second.await()
        third.await()

        assertEquals(listOf("third", "second", "first"), order)
        assertEquals(0, queue.waitingCount)
    }

    @Test fun `cancelling a waiting task removes it and never blocks subsequent tasks`() = runTest {
        val queue = LifoPermitQueue(maxPermits = 1)
        val order = mutableListOf<String>()

        queue.acquire()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withPermit { order.add("first") }
        }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withPermit { order.add("cancelled") }
        }
        val third = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withPermit { order.add("third") }
        }

        assertEquals(3, queue.waitingCount)
        cancelled.cancel()
        assertEquals(2, queue.waitingCount)

        queue.release()
        assertTrue(runCatching { cancelled.await() }.exceptionOrNull() is CancellationException)
        third.await()
        first.await()

        assertEquals(listOf("third", "first"), order)
        assertEquals(0, queue.waitingCount)

        // Permit must have been fully returned so a later task runs without stalling.
        queue.withPermit { order.add("after") }
        assertEquals(listOf("third", "first", "after"), order)
    }

    @Test fun `concurrent permit count never exceeds maxPermits`() = runTest {
        val queue = LifoPermitQueue(maxPermits = 2)
        val waiters = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()

        queue.acquire()
        queue.acquire()
        repeat(4) {
            waiters += async(start = CoroutineStart.UNDISPATCHED) {
                queue.withPermit { Unit }
            }
        }
        assertEquals(4, queue.waitingCount)

        queue.release()
        queue.release()
        waiters.forEach { it.await() }
        assertEquals(0, queue.waitingCount)
    }
}
