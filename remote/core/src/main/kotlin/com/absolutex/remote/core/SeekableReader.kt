package com.absolutex.remote.core

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Seekable reads over one remote file through a [BlockCache]. Missing ranges are coalesced:
 * one contiguous transport read covers all absent blocks in the span, because on a LAN one
 * larger read is cheaper than N round trips.
 *
 * Concurrency: network fetches run OUTSIDE the cache monitor using per-block single-flight
 * latches. Distinct page prefetches hit SMB/HTTP in parallel instead of serialising behind one
 * global lock, while two threads requesting the same uncached block share one transport read.
 *
 * Reads wider than the cache stream window by window instead of dying with "cache miss after
 * fetch" — a span the cache cannot hold would evict its own head before it is copied.
 */
class SeekableReader(
    private val transport: RangeTransport,
    val sizeBytes: Long,
    private val cache: BlockCache = BlockCache(),
) {
    private val guard = Any()
    private val inFlight = HashMap<Long, CountDownLatch>()
    private val fetchedCounter = AtomicLong(0L)
    private val callsCounter = AtomicInteger(0)

    /** Transport bytes fetched so far — the test hook proving we never pull the whole file. */
    val bytesFetched: Long
        get() = fetchedCounter.get()

    /** Transport round trips so far — coalescing is observable here, not on a stopwatch. */
    val readCalls: Int
        get() = callsCounter.get()

    init {
        require(sizeBytes >= 0) { "negative size: $sizeBytes" }
    }

    @Throws(IOException::class)
    fun readAt(offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "negative offset: $offset" }
        require(length >= 0) { "negative length: $length" }
        if (length == 0) return ByteArray(0)
        if (offset + length > sizeBytes) throw IOException("read past end: $offset+$length > $sizeBytes")
        // A span covering more blocks than the cache holds can never survive a round
        // trip through it: its own tail evicts its head before it is copied ("cache miss
        // after fetch"). Bypass the cache for these and assemble straight from transport.
        return if (spanBlocks(offset, length) * cache.blockSize > cache.maxBytes) {
            fetchDirect(offset, length)
        } else {
            readCached(offset, length)
        }
    }

    /** Blocks touched by a span: the superset that must fit, whatever the alignment. */
    private fun spanBlocks(offset: Long, length: Int): Long =
        (offset + length - 1) / cache.blockSize - offset / cache.blockSize + 1

    private fun readCached(offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val pos = offset + done
            val block = pos / cache.blockSize
            val blockStart = block * cache.blockSize
            var data = cache.get(block)
            if (data == null) {
                fetchOrAwaitSpan(pos, offset + length)
                data = cache.get(block)
                    ?: throw IOException("cache miss after fetch at block $block")
            }
            val from = (pos - blockStart).toInt()
            val take = minOf(data.size - from, length - done)
            data.copyInto(out, done, from, from + take)
            done += take
        }
        return out
    }

    private fun fetchDirect(offset: Long, length: Int): ByteArray {
        // One transport read never buffers more than this, however wide the span is.
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val chunk = minOf(DIRECT_CHUNK_BYTES, length - done)
            val bytes = transport.readAt(offset + done, chunk)
            fetchedCounter.addAndGet(bytes.size.toLong())
            callsCounter.incrementAndGet()
            bytes.copyInto(out, done)
            done += bytes.size
        }
        return out
    }

    /** Entry-data stream: pages decode straight from ranged reads, never a temp file. */
    @Throws(IOException::class)
    fun openStream(offset: Long, length: Long): InputStream {
        require(offset >= 0) { "negative offset: $offset" }
        require(length >= 0) { "negative length: $length" }
        if (offset + length > sizeBytes) throw IOException("stream past end")
        return RangeInputStream(offset, length)
    }

    /** Drops cached blocks, releasing the working set on book close. */
    fun evictAll() {
        synchronized(guard) { cache.clear() }
    }

    /**
     * Fetches missing blocks in [from, untilExclusive) without holding [guard] across the
     * network call. Blocks already being fetched by another thread are awaited via their
     * single-flight latch instead of duplicated on the wire.
     */
    private fun fetchOrAwaitSpan(from: Long, untilExclusive: Long) {
        val firstBlock = from / cache.blockSize
        val lastBlock = (untilExclusive - 1) / cache.blockSize
        var block = firstBlock
        while (block <= lastBlock) {
            var waitLatch: CountDownLatch? = null
            var claimStart = -1L
            var claimEnd = -1L
            var ownLatch: CountDownLatch? = null

            synchronized(guard) {
                if (cache.get(block) != null) {
                    block++
                    return@synchronized
                }
                val existing = inFlight[block]
                if (existing != null) {
                    waitLatch = existing
                } else {
                    claimStart = block
                    var end = block
                    while (
                        end + 1 <= lastBlock &&
                        cache.get(end + 1) == null &&
                        !inFlight.containsKey(end + 1)
                    ) {
                        end++
                    }
                    claimEnd = end
                    val latch = CountDownLatch(1)
                    ownLatch = latch
                    for (b in claimStart..claimEnd) {
                        inFlight[b] = latch
                    }
                }
            }

            if (waitLatch != null) {
                awaitLatch(waitLatch)
                // Re-check same block on next loop iteration (either cached now or retry if peer failed).
                continue
            }

            if (ownLatch != null) {
                try {
                    val start = claimStart * cache.blockSize
                    val stop = minOf((claimEnd + 1) * cache.blockSize, sizeBytes)
                    val bytes = transport.readAt(start, (stop - start).toInt())
                    fetchedCounter.addAndGet(bytes.size.toLong())
                    callsCounter.incrementAndGet()
                    var cursor = 0
                    var current = claimStart
                    while (current <= claimEnd) {
                        val piece = minOf(cache.blockSize, bytes.size - cursor)
                        cache.put(current, bytes.copyOfRange(cursor, cursor + piece))
                        cursor += piece
                        current++
                    }
                } finally {
                    synchronized(guard) {
                        for (b in claimStart..claimEnd) {
                            if (inFlight[b] === ownLatch) {
                                inFlight.remove(b)
                            }
                        }
                    }
                    ownLatch.countDown()
                }
                block = claimEnd + 1
            }
        }
    }

    private fun awaitLatch(latch: CountDownLatch) {
        try {
            latch.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted waiting for remote block", e)
        }
    }

    private inner class RangeInputStream(
        private var position: Long,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val byte = readAt(position, 1)
            position++
            remaining--
            return byte[0].toInt() and BYTE_MASK
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            // Chunked through the block cache: one huge readAt would bypass block reuse.
            val take = minOf(len.toLong(), remaining, STREAM_CHUNK_BYTES.toLong()).toInt()
            val bytes = readAt(position, take)
            bytes.copyInto(buffer, off, 0, bytes.size)
            position += bytes.size
            remaining -= bytes.size
            return bytes.size
        }
    }

    companion object {
        private const val BYTE_MASK = 0xFF
        private const val STREAM_CHUNK_BYTES = 64 * 1024

        /** One transport read never buffers more than this, however wide the span is. */
        private const val DIRECT_CHUNK_BYTES = 8 * 1024 * 1024
    }
}
