package com.absolutex.core.thumbnails

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Bounded permit gate whose waiting callers are served in **LIFO** order so the most recent
 * viewport thumbnail request always runs ahead of scrolled-past requests.
 *
 * Cancelled waiters remove themselves from the stack immediately and never consume a permit or
 * block subsequent callers.
 */
internal class LifoPermitQueue(maxPermits: Int) {
    private class Waiter(val cont: CancellableContinuation<Unit>) {
        var cancelled = false
        var resumed = false
    }

    private val lock = Any()
    private var available = maxPermits
    private val waiters = ArrayDeque<Waiter>()

    init {
        require(maxPermits > 0) { "maxPermits must be positive: $maxPermits" }
    }

    internal val waitingCount: Int
        get() = synchronized(lock) { waiters.size }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        return try {
            block()
        } finally {
            release()
        }
    }

    suspend fun acquire() {
        val granted = synchronized(lock) {
            if (available > 0) {
                available--
                true
            } else {
                false
            }
        }
        if (granted) return

        suspendCancellableCoroutine { cont ->
            val waiter = Waiter(cont)
            val immediate = synchronized(lock) {
                if (available > 0) {
                    available--
                    waiter.resumed = true
                    true
                } else {
                    waiters.addLast(waiter)
                    false
                }
            }
            if (immediate) {
                cont.resume(Unit) { _, _, _ -> release() }
            } else {
                cont.invokeOnCancellation {
                    synchronized(lock) {
                        if (!waiter.resumed) {
                            waiter.cancelled = true
                            waiters.remove(waiter)
                        }
                    }
                }
            }
        }
    }

    fun release() {
        val next = synchronized(lock) {
            var candidate: Waiter? = null
            while (waiters.isNotEmpty()) {
                val waiter = waiters.removeLast()
                if (!waiter.cancelled && waiter.cont.isActive) {
                    waiter.resumed = true
                    candidate = waiter
                    break
                }
            }
            if (candidate == null) {
                available++
            }
            candidate
        } ?: return
        next.cont.resume(Unit) { _, _, _ -> release() }
    }
}
