package com.absolutex.core.vfs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.Closeable
import kotlin.math.abs

/** Byte span of a single comic/archive page inside a [VfsStream]. */
data class VfsByteRange(val offset: Long, val length: Int)

/**
 * Barrier-free Layer 1 background network byte prefetcher (architecture §2.5).
 *
 * Runs completely outside `PrefetchEngine.WindowStage` so page `N+1` is immediately available
 * for decoding without ever waiting on page `N+15`. On direction reversal or jump/seek it
 * immediately cancels in-flight prefetch work and invokes [VfsStream.cancelPrefetch].
 */
class BackgroundBytePrefetcher(
    private val stream: VfsStream,
    private val scope: CoroutineScope,
    private val pageRangeProvider: (pageIndex: Int) -> VfsByteRange?,
    private val pageCount: Int,
    private val windowPages: Int = DEFAULT_WINDOW_PAGES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onPagePrefetched: ((pageIndex: Int) -> Unit)? = null,
) : Closeable {

    private val lock = Any()
    private var activeJob: Job? = null
    private var lastPageIndex: Int = -1
    private var lastDirection: Int = 0

    init {
        require(windowPages in MIN_WINDOW_PAGES..MAX_WINDOW_PAGES) {
            "windowPages must be in $MIN_WINDOW_PAGES..$MAX_WINDOW_PAGES, got $windowPages"
        }
    }

    /**
     * Schedules asynchronous lookahead prefetch for the next [windowPages] pages along [direction]
     * (`+1` forward, `-1` backward). Never blocks the caller.
     */
    fun onPageVisible(pageIndex: Int, direction: Int = 1) {
        val dir = if (direction < 0) -1 else 1
        val targets = buildTargetList(pageIndex, dir)

        val shouldCancel: Boolean
        val oldJob: Job?
        synchronized(lock) {
            val reversed = lastDirection != 0 && dir != lastDirection
            val jumped = lastPageIndex != -1 && abs(pageIndex - lastPageIndex) > 1
            shouldCancel = reversed || jumped
            oldJob = activeJob
            lastPageIndex = pageIndex
            lastDirection = dir
            activeJob = null
        }

        if (shouldCancel) {
            stream.cancelPrefetch()
        }
        oldJob?.cancel()

        if (targets.isEmpty()) return

        val job = scope.launch(ioDispatcher) {
            for (targetPage in targets) {
                currentCoroutineContext().ensureActive()
                val range = pageRangeProvider(targetPage) ?: continue
                if (range.length <= 0) continue
                if (stream.isRangeCached(range.offset, range.length)) {
                    onPagePrefetched?.invoke(targetPage)
                    continue
                }
                try {
                    stream.preadExact(range.offset, range.length, VfsPriority.PREFETCH)
                    onPagePrefetched?.invoke(targetPage)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort prefetch; foreground reads surface real I/O errors.
                }
            }
        }

        synchronized(lock) {
            if (lastPageIndex == pageIndex && lastDirection == dir) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
    }

    /** Cancels any active lookahead prefetch immediately. */
    fun cancel() {
        val job: Job?
        synchronized(lock) {
            job = activeJob
            activeJob = null
        }
        stream.cancelPrefetch()
        job?.cancel()
    }

    override fun close() {
        cancel()
    }

    private fun buildTargetList(pageIndex: Int, dir: Int): List<Int> {
        val out = ArrayList<Int>(windowPages)
        for (step in 1..windowPages) {
            val idx = pageIndex + step * dir
            if (idx !in 0 until pageCount) break
            out.add(idx)
        }
        return out
    }

    companion object {
        const val MIN_WINDOW_PAGES = 8
        const val MAX_WINDOW_PAGES = 15
        const val DEFAULT_WINDOW_PAGES = 12
    }
}
