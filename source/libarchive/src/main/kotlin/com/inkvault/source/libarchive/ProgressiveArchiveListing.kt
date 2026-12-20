package com.inkvault.source.libarchive

import com.inkvault.model.Page
import com.inkvault.source.EntryFilter
import com.inkvault.source.NaturalOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Receives archive entry headers as they are probed by [LibArchive.nativeIndexEntries].
 *
 * Called from native code, so the method name and signature are fixed by archive_jni.c and kept
 * by consumer-rules.pro.
 */
internal interface ArchiveIndexSink {
    /**
     * Reports one regular-file entry header in archive order. Return false to stop scanning early.
     */
    fun onHeader(ordinal: Int, name: ByteArray, headerOffset: Long, packSize: Long): Boolean
}

/** Snapshot released as soon as the first [ProgressiveArchiveListing.initialBatchSize] pages exist. */
data class InitialArchiveSnapshot(
    val pages: List<Page>,
    val ordinals: IntArray,
    val reachedEnd: Boolean,
)

/** Full result after background indexing finishes (or stops on cancel/error). */
data class CompleteArchiveListing(
    val pages: List<Page>,
    val ordinals: IntArray,
    val offsetEntries: List<ArchiveOffsetEntry>,
    val isComplete: Boolean,
)

/**
 * Progressive archive opener for inline-header containers (RAR/TAR).
 *
 * Emits an [InitialArchiveSnapshot] as soon as the first [initialBatchSize] (default `8`) valid
 * image pages have been discovered so the reader can render the first screen immediately while the
 * remaining headers continue scanning in the background. When an archive has fewer than
 * [initialBatchSize] pages (or 0 pages), the snapshot is released as soon as the scan finishes.
 *
 * Always releases waiting callers on completion, cancellation, or error — never deadlocks.
 */
class ProgressiveArchiveListing(
    val initialBatchSize: Int = DEFAULT_INITIAL_BATCH_SIZE,
) {
    init {
        require(initialBatchSize > 0) { "initialBatchSize must be > 0, was $initialBatchSize" }
    }

    private val initialLatch = CountDownLatch(1)
    private val initialEmitted = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val initialRef = AtomicReference<InitialArchiveSnapshot?>(null)
    private val completeRef = AtomicReference<CompleteArchiveListing?>(null)
    private val errorRef = AtomicReference<Throwable?>(null)

    /** True once the initial batch (or EOF/error) has been signaled. */
    val isInitialReady: Boolean get() = initialLatch.count == 0L

    /** The initial snapshot, or null if not yet ready or if the scan failed before emitting. */
    val initialSnapshot: InitialArchiveSnapshot? get() = initialRef.get()

    /** The complete listing after [runScan] finishes, or null while still running. */
    val completeListing: CompleteArchiveListing? get() = completeRef.get()

    /** Error thrown by the scanner lambda, if any. */
    val failure: Throwable? get() = errorRef.get()

    /** Requests early termination of the ongoing header scan. */
    fun cancel() {
        cancelled.set(true)
    }

    /** Blocks until the initial batch is ready (or EOF/error/timeout). Returns null on timeout. */
    fun awaitInitial(timeoutMs: Long = Long.MAX_VALUE): InitialArchiveSnapshot? {
        if (timeoutMs == Long.MAX_VALUE) {
            initialLatch.await()
        } else {
            if (!initialLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        }
        return initialRef.get()
    }

    /**
     * Runs a header scan using [scan]. The lambda receives an [onHeader] callback that records each
     * entry's `(ordinal, name, headerOffset, packSize, isSolid)` and returns `true` to continue or
     * `false` to stop early.
     *
     * Calls [onInitialReady] at most once as soon as [initialBatchSize] valid page entries are
     * collected (or upon EOF if fewer exist).
     */
    fun runScan(
        onInitialReady: ((InitialArchiveSnapshot) -> Unit)? = null,
        scan: (
            emit: (ordinal: Int, name: String, headerOffset: Long, packSize: Long, isSolid: Boolean) -> Boolean,
        ) -> Boolean,
    ): CompleteArchiveListing {
        val allPages = ArrayList<Pair<Int, String>>()
        val offsetEntries = ArrayList<ArchiveOffsetEntry>()
        var isComplete = false

        try {
            isComplete = scan { ordinal, name, headerOffset, packSize, isSolid ->
                if (cancelled.get()) return@scan false
                offsetEntries += ArchiveOffsetEntry(
                    ordinal = ordinal,
                    headerOffset = headerOffset,
                    packSize = packSize,
                    isSolid = isSolid,
                )
                if (EntryFilter.isPage(name)) {
                    allPages += ordinal to name
                    if (allPages.size >= initialBatchSize && initialEmitted.compareAndSet(false, true)) {
                        val snapshot = buildInitialSnapshot(allPages, reachedEnd = false)
                        initialRef.set(snapshot)
                        try {
                            onInitialReady?.invoke(snapshot)
                        } finally {
                            initialLatch.countDown()
                        }
                    }
                }
                !cancelled.get()
            }
        } catch (t: Throwable) {
            errorRef.set(t)
            if (initialEmitted.compareAndSet(false, true)) {
                initialLatch.countDown()
            }
            throw t
        }

        // If archive had fewer than initialBatchSize pages (or was cancelled early), release now.
        if (initialEmitted.compareAndSet(false, true)) {
            val snapshot = buildInitialSnapshot(allPages, reachedEnd = isComplete)
            initialRef.set(snapshot)
            try {
                onInitialReady?.invoke(snapshot)
            } finally {
                initialLatch.countDown()
            }
        }

        val sorted = allPages.sortedWith(compareBy(NaturalOrder) { it.second })
        val finalPages = sorted.mapIndexed { i, (_, name) -> Page(index = i, entryName = name) }
        val finalOrdinals = IntArray(sorted.size) { sorted[it].first }
        return CompleteArchiveListing(
            pages = finalPages,
            ordinals = finalOrdinals,
            offsetEntries = offsetEntries,
            isComplete = isComplete && !cancelled.get(),
        ).also { completeRef.set(it) }
    }

    private fun buildInitialSnapshot(
        collected: List<Pair<Int, String>>,
        reachedEnd: Boolean,
    ): InitialArchiveSnapshot {
        val pages = collected.mapIndexed { i, (_, name) -> Page(index = i, entryName = name) }
        val ordinals = IntArray(collected.size) { collected[it].first }
        return InitialArchiveSnapshot(pages = pages, ordinals = ordinals, reachedEnd = reachedEnd)
    }

    companion object {
        /** Number of valid image pages needed before releasing first-screen rendering. */
        const val DEFAULT_INITIAL_BATCH_SIZE = 8
    }
}
