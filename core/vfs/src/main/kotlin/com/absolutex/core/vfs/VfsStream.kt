package com.absolutex.core.vfs

import java.io.Closeable
import java.io.IOException

/** Priority hint matching `AbsxPriority` in `native/absx-vfs/include/absx_vfs.h`. */
enum class VfsPriority(val code: Int) {
    VISIBLE(0),
    HEADER(1),
    PREFETCH(2),
    COVER(3),
}

/** Snapshot of cache & transfer telemetry matching `AbsxStreamMetrics`. */
data class VfsStreamMetrics(
    val bytesPerSec: Long = 0L,
    val l1HitBytes: Long = 0L,
    val l2HitBytes: Long = 0L,
    val netFetchedBytes: Long = 0L,
    val inFlightCredits: Int = 0,
)

/**
 * Backend-agnostic seekable VFS stream contract shared across SMB, FTP, Cloud and local offline
 * sources. Implementations back onto the crash-safe SparseBlockCache.
 */
interface VfsStream : Closeable {
    val sizeBytes: Long

    @Throws(IOException::class)
    fun preadExact(offset: Long, length: Int, priority: VfsPriority = VfsPriority.VISIBLE): ByteArray

    fun isRangeCached(offset: Long, length: Int): Boolean = false

    fun prefetchHint(offset: Long, length: Int) = Unit

    fun cancelPrefetch() = Unit

    fun metrics(): VfsStreamMetrics = VfsStreamMetrics()
}
