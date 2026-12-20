package com.inkvault.core.vfs

import com.inkvault.remote.core.RangeTransport
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min

/**
 * Pure-Kotlin CRC32C (Castagnoli, polynomial 0x82F63B78) matching `absx-cache::crc32c`.
 */
internal object Crc32c {
    private val table = IntArray(256).apply {
        for (i in 0 until 256) {
            var crc = i
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x82F63B78.toInt() else crc ushr 1
            }
            this[i] = crc
        }
    }

    fun update(initial: Int, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var crc = initial.inv()
        val end = offset + length
        for (i in offset until end) {
            val idx = (crc xor (bytes[i].toInt() and 0xFF)) and 0xFF
            crc = (crc ushr 8) xor table[idx]
        }
        return crc.inv()
    }
}

/**
 * Crash-safe `.bits` bitmap format and physical-quota LRU helper matching `absx-cache::bitset`.
 * Never uses `mmap` to write persistent `.bits`.
 */
object SparseBitsFormat {
    private val MAGIC = byteArrayOf(
        'A'.code.toByte(), 'B'.code.toByte(), 'S'.code.toByte(), 'X'.code.toByte(),
        'B'.code.toByte(), 'I'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte(),
    )
    private const val VERSION = 1
    const val HEADER_LEN = 32
    private val tmpSeq = AtomicLong(0)

    fun blockCount(fileSize: Long, blockSize: Int): Int {
        if (fileSize <= 0L || blockSize <= 0) return 0
        val bs = blockSize.toLong()
        return ((fileSize + bs - 1L) / bs).toInt()
    }

    fun bitmapByteLen(numBlocks: Int): Int = (numBlocks + 7) / 8

    fun popcount(bits: ByteArray): Long {
        var total = 0L
        for (b in bits) {
            total += Integer.bitCount(b.toInt() and 0xFF).toLong()
        }
        return total
    }

    fun isBitSet(bits: ByteArray, blockIdx: Int): Boolean {
        val byteIdx = blockIdx ushr 3
        if (byteIdx !in bits.indices) return false
        val mask = 1 shl (blockIdx and 7)
        return (bits[byteIdx].toInt() and mask) != 0
    }

    fun setBit(bits: ByteArray, blockIdx: Int) {
        val byteIdx = blockIdx ushr 3
        if (byteIdx !in bits.indices) return
        val mask = 1 shl (blockIdx and 7)
        bits[byteIdx] = (bits[byteIdx].toInt() or mask).toByte()
    }

    fun encode(blockSize: Int, fileSize: Long, bitmap: ByteArray): ByteArray {
        val out = ByteArray(HEADER_LEN + bitmap.size)
        MAGIC.copyInto(out, 0)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(8, VERSION)
        buf.putInt(12, blockSize)
        buf.putLong(16, fileSize)
        buf.putInt(24, bitmap.size)
        val headerCrc = Crc32c.update(0, out, 0, 28)
        val fullCrc = Crc32c.update(headerCrc, bitmap, 0, bitmap.size)
        buf.putInt(28, fullCrc)
        bitmap.copyInto(out, HEADER_LEN)
        return out
    }

    data class DecodedBits(val blockSize: Int, val fileSize: Long, val bitmap: ByteArray)

    fun decode(raw: ByteArray): DecodedBits? {
        if (raw.size < HEADER_LEN) return null
        for (i in MAGIC.indices) {
            if (raw[i] != MAGIC[i]) return null
        }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.getInt(8)
        if (version != VERSION) return null
        val blockSize = buf.getInt(12)
        if (blockSize <= 0) return null
        val fileSize = buf.getLong(16)
        val bitmapLen = buf.getInt(24)
        val storedCrc = buf.getInt(28)
        if (bitmapLen < 0 || raw.size != HEADER_LEN + bitmapLen) return null
        val headerCrc = Crc32c.update(0, raw, 0, 28)
        val computedCrc = Crc32c.update(headerCrc, raw, HEADER_LEN, bitmapLen)
        if (storedCrc != computedCrc) return null
        val expectedLen = bitmapByteLen(blockCount(fileSize, blockSize))
        if (bitmapLen != expectedLen) return null
        val bitmap = raw.copyOfRange(HEADER_LEN, raw.size)
        return DecodedBits(blockSize, fileSize, bitmap)
    }

    fun loadChecked(bitsFile: File, expectedBlockSize: Int, expectedFileSize: Long): ByteArray? {
        if (!bitsFile.isFile) return null
        val raw = runCatching { bitsFile.readBytes() }.getOrNull() ?: return null
        val decoded = decode(raw) ?: return null
        if (decoded.blockSize != expectedBlockSize || decoded.fileSize != expectedFileSize) return null
        return decoded.bitmap
    }

    /**
     * Atomically writes `.bits` via sibling temp file + `force(true)` + atomic rename.
     * Caller MUST have called `force(false)` (`fdatasync`) on `.sparse` first.
     */
    fun saveAtomic(bitsFile: File, blockSize: Int, fileSize: Long, bitmap: ByteArray) {
        val parent = bitsFile.parentFile ?: File(".")
        parent.mkdirs()
        val seq = tmpSeq.incrementAndGet()
        val tmpFile = File(parent, "${bitsFile.name}.tmp.$seq")
        val encoded = encode(blockSize, fileSize, bitmap)
        try {
            RandomAccessFile(tmpFile, "rw").use { raf ->
                raf.write(encoded)
                raf.channel.force(true)
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    bitsFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    bitsFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    /** Physical cache footprint strictly computed from `popcount(ready_bits) * blockSize`. */
    fun physicalBytesForBitsFile(bitsFile: File): Long {
        if (!bitsFile.isFile) return 0L
        val raw = runCatching { bitsFile.readBytes() }.getOrNull() ?: return 0L
        val decoded = decode(raw) ?: return 0L
        return popcount(decoded.bitmap) * decoded.blockSize.toLong()
    }

    fun totalPhysicalBytes(cacheDir: File): Long {
        val files = cacheDir.listFiles { f -> f.isFile && f.extension == "bits" } ?: return 0L
        return files.sumOf { physicalBytesForBitsFile(it) }
    }

    /**
     * Enforces [maxBytes] on [cacheDir] by deleting oldest-modified books (`.bits` + `.sparse`)
     * not in [pinnedKeys]. Usage is counted strictly by `popcount(ready_bits) * blockSize`.
     */
    fun enforceL2Quota(cacheDir: File, maxBytes: Long, pinnedKeys: Set<String> = emptySet()): Int {
        if (!cacheDir.isDirectory) return 0
        data class Entry(
            val stem: String,
            val bitsFile: File,
            val sparseFile: File,
            val physicalBytes: Long,
            val mtime: Long,
            val pinned: Boolean,
        )

        val entries = cacheDir.listFiles { f -> f.isFile && f.extension == "bits" }
            ?.map { bits ->
                val stem = bits.nameWithoutExtension
                Entry(
                    stem = stem,
                    bitsFile = bits,
                    sparseFile = File(cacheDir, "$stem.sparse"),
                    physicalBytes = physicalBytesForBitsFile(bits),
                    mtime = bits.lastModified(),
                    pinned = stem in pinnedKeys,
                )
            }
            ?: return 0

        var total = entries.sumOf { it.physicalBytes }
        if (total <= maxBytes) return 0

        var evicted = 0
        for (entry in entries.sortedWith(compareBy({ it.mtime }, { it.stem }))) {
            if (total <= maxBytes) break
            if (entry.pinned) continue
            entry.bitsFile.delete()
            entry.sparseFile.delete()
            total = (total - entry.physicalBytes).coerceAtLeast(0L)
            evicted++
        }
        return evicted
    }

    fun sanitizeKey(key: String): String {
        val cleaned = buildString(key.length) {
            for (ch in key) {
                if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') {
                    append(ch)
                } else {
                    append('_')
                }
            }
        }
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "default" else cleaned
    }
}

/**
 * Crash-safe two-tier [VfsStream] backed by any [RangeTransport].
 *
 * - L1 RAM: 32 MiB default, 16-shard LRU + Single-Flight coalescing.
 * - L2 Disk: `<cacheDir>/<key>.sparse` + `<key>.bits` (`fdatasync` before atomic CRC32C `.bits`).
 * - Header anti-amplification: [VfsPriority.HEADER] reads 64 KiB sub-blocks when full 512 KiB
 *   block is not yet cached.
 */
class SparseCachedVfsStream(
    private val transport: RangeTransport,
    cacheDir: File? = null,
    cacheKey: String? = null,
    val blockSize: Int = DEFAULT_BLOCK_SIZE,
    val headerSubBlockSize: Int = DEFAULT_HEADER_SUB_BLOCK_SIZE,
    l1MaxBytes: Int = DEFAULT_L1_BYTES,
    private val l2MaxBytes: Long = DEFAULT_L2_QUOTA_BYTES,
    private val syncIntervalBlocks: Int = 1,
) : VfsStream {

    override val sizeBytes: Long = transport.sizeBytes()

    private val closed = AtomicBoolean(false)
    private val startNanos = System.nanoTime()
    private val l1HitBytes = AtomicLong(0L)
    private val l2HitBytes = AtomicLong(0L)
    private val netFetchedBytes = AtomicLong(0L)
    private val inFlightCredits = AtomicInteger(0)

    private val l1ShardBudget = (l1MaxBytes / L1_SHARDS).coerceAtLeast(blockSize)
    private val l1Shards = Array(L1_SHARDS) { L1Shard(l1ShardBudget) }
    private val flightShards = Array(L1_SHARDS) { FlightShard() }

    private val l2Dir: File? = if (cacheDir != null && !cacheKey.isNullOrBlank()) cacheDir else null
    private val l2Stem: String? = if (l2Dir != null && cacheKey != null) SparseBitsFormat.sanitizeKey(cacheKey) else null
    private val l2Store: L2Store? = if (l2Dir != null && l2Stem != null) {
        L2Store.open(l2Dir, l2Stem, sizeBytes, blockSize, syncIntervalBlocks.coerceAtLeast(1))
    } else {
        null
    }

    private val prefetchGen = AtomicLong(0L)
    private val prefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "absx-vfs-prefetch").apply { isDaemon = true }
    }

    override fun preadExact(offset: Long, length: Int, priority: VfsPriority): ByteArray {
        checkNotClosed()
        require(offset >= 0L) { "Negative offset: $offset" }
        require(length >= 0) { "Negative length: $length" }
        if (length == 0) {
            if (offset > sizeBytes) throw EOFException("Offset $offset past EOF $sizeBytes")
            return ByteArray(0)
        }
        val end = offset + length.toLong()
        if (end < offset || end > sizeBytes) {
            throw EOFException("Range [$offset, $end) exceeds file size $sizeBytes")
        }

        val out = ByteArray(length)
        if (priority == VfsPriority.HEADER) {
            readHeaderSubBlocks(offset, out)
            return out
        }

        val bs = blockSize.toLong()
        var cur = offset
        var written = 0
        while (written < length) {
            val blockIdx = cur / bs
            val blockStart = blockIdx * bs
            val inBlock = (cur - blockStart).toInt()
            val blockLen = min(bs, sizeBytes - blockStart).toInt()
            val take = min(length - written, blockLen - inBlock)

            val block = getFullBlock(blockIdx)
            block.copyInto(out, written, inBlock, inBlock + take)
            cur += take.toLong()
            written += take
        }
        return out
    }

    override fun isRangeCached(offset: Long, length: Int): Boolean {
        if (offset < 0L || length < 0) return false
        if (length == 0) return offset <= sizeBytes
        val end = offset + length.toLong()
        if (end < offset || end > sizeBytes) return false

        val bs = blockSize.toLong()
        val firstBlock = offset / bs
        val lastBlock = (end - 1L) / bs
        for (blockIdx in firstBlock..lastBlock) {
            val key = EntryKey.Block(blockIdx)
            if (l1Shards[key.shard()].contains(key)) continue
            if (l2Store?.isBlockReady(blockIdx.toInt()) == true) continue
            return false
        }
        return true
    }

    override fun prefetchHint(offset: Long, length: Int) {
        if (closed.get() || length <= 0 || offset < 0L || offset >= sizeBytes) return
        val clampedEnd = min(sizeBytes, offset + length.toLong())
        val gen = prefetchGen.incrementAndGet()
        prefetchExecutor.execute {
            val bs = blockSize.toLong()
            val firstBlock = offset / bs
            val lastBlock = (clampedEnd - 1L) / bs
            for (blockIdx in firstBlock..lastBlock) {
                if (closed.get() || prefetchGen.get() != gen) break
                try {
                    getFullBlock(blockIdx)
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    override fun cancelPrefetch() {
        prefetchGen.incrementAndGet()
    }

    override fun metrics(): VfsStreamMetrics {
        val net = netFetchedBytes.get()
        val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
        val bps = (net * 1000L) / elapsedMs
        return VfsStreamMetrics(
            bytesPerSec = bps,
            l1HitBytes = l1HitBytes.get(),
            l2HitBytes = l2HitBytes.get(),
            netFetchedBytes = net,
            inFlightCredits = inFlightCredits.get(),
        )
    }

    fun physicalL2Bytes(): Long = l2Store?.physicalBytes() ?: 0L

    fun flushBits() {
        l2Store?.flushBits()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        prefetchGen.incrementAndGet()
        prefetchExecutor.shutdownNow()
        runCatching { l2Store?.close() }
        runCatching { transport.close() }
    }

    private fun readHeaderSubBlocks(offset: Long, dst: ByteArray) {
        val bs = blockSize.toLong()
        val sub = headerSubBlockSize.toLong()
        var cur = offset
        var written = 0
        while (written < dst.size) {
            val blockIdx = cur / bs
            val blockStart = blockIdx * bs
            val full = tryGetCachedBlock(blockIdx)
            if (full != null) {
                val inBlock = (cur - blockStart).toInt()
                val take = min(dst.size - written, full.size - inBlock)
                full.copyInto(dst, written, inBlock, inBlock + take)
                cur += take.toLong()
                written += take
                continue
            }

            val subIdx = cur / sub
            val subStart = subIdx * sub
            val inSub = (cur - subStart).toInt()
            val subLen = min(sub, sizeBytes - subStart).toInt()
            val take = min(dst.size - written, subLen - inSub)

            val subBytes = getHeaderSubBlock(subIdx, subStart, subLen)
            subBytes.copyInto(dst, written, inSub, inSub + take)
            cur += take.toLong()
            written += take
        }
    }

    private fun tryGetCachedBlock(blockIdx: Long): ByteArray? {
        val key = EntryKey.Block(blockIdx)
        val shard = key.shard()
        l1Shards[shard].get(key)?.let {
            l1HitBytes.addAndGet(it.size.toLong())
            return it
        }
        val fromL2 = l2Store?.readBlock(blockIdx.toInt()) ?: return null
        l2HitBytes.addAndGet(fromL2.size.toLong())
        l1Shards[shard].put(key, fromL2)
        return fromL2
    }

    private fun getFullBlock(blockIdx: Long): ByteArray {
        val key = EntryKey.Block(blockIdx)
        val shard = key.shard()

        l1Shards[shard].get(key)?.let {
            l1HitBytes.addAndGet(it.size.toLong())
            return it
        }

        val (flight, isLeader) = flightShards[shard].claim(key)
        if (!isLeader) {
            val data = flight.await()
            l1HitBytes.addAndGet(data.size.toLong())
            return data
        }

        try {
            l1Shards[shard].get(key)?.let {
                l1HitBytes.addAndGet(it.size.toLong())
                flight.complete(it)
                return it
            }
            l2Store?.readBlock(blockIdx.toInt())?.let {
                l2HitBytes.addAndGet(it.size.toLong())
                l1Shards[shard].put(key, it)
                flight.complete(it)
                return it
            }

            val offset = blockIdx * blockSize.toLong()
            val len = min(blockSize.toLong(), sizeBytes - offset).toInt()
            inFlightCredits.incrementAndGet()
            val data = try {
                transport.readAt(offset, len)
            } finally {
                inFlightCredits.decrementAndGet()
            }
            if (data.size != len) {
                throw EOFException("Short read at $offset: got ${data.size}, expected $len")
            }
            netFetchedBytes.addAndGet(len.toLong())

            if (l2Store != null) {
                l2Store.writeBlock(blockIdx.toInt(), data)
                val dir = l2Dir
                val stem = l2Stem
                if (dir != null && stem != null) {
                    runCatching {
                        SparseBitsFormat.enforceL2Quota(dir, l2MaxBytes, setOf(stem))
                    }
                }
            }

            l1Shards[shard].put(key, data)
            flight.complete(data)
            return data
        } catch (t: Throwable) {
            flight.fail(t)
            throw t
        } finally {
            flightShards[shard].release(key, flight)
        }
    }

    private fun getHeaderSubBlock(subIdx: Long, subStart: Long, subLen: Int): ByteArray {
        val key = EntryKey.SubBlock(subIdx)
        val shard = key.shard()

        l1Shards[shard].get(key)?.let {
            l1HitBytes.addAndGet(it.size.toLong())
            return it
        }

        val (flight, isLeader) = flightShards[shard].claim(key)
        if (!isLeader) {
            val data = flight.await()
            l1HitBytes.addAndGet(data.size.toLong())
            return data
        }

        try {
            l1Shards[shard].get(key)?.let {
                l1HitBytes.addAndGet(it.size.toLong())
                flight.complete(it)
                return it
            }

            inFlightCredits.incrementAndGet()
            val data = try {
                transport.readAt(subStart, subLen)
            } finally {
                inFlightCredits.decrementAndGet()
            }
            if (data.size != subLen) {
                throw EOFException("Short header read at $subStart: got ${data.size}, expected $subLen")
            }
            netFetchedBytes.addAndGet(subLen.toLong())
            l1Shards[shard].put(key, data)
            flight.complete(data)
            return data
        } catch (t: Throwable) {
            flight.fail(t)
            throw t
        } finally {
            flightShards[shard].release(key, flight)
        }
    }

    private fun checkNotClosed() {
        if (closed.get()) throw IOException("VfsStream is closed")
    }

    private sealed class EntryKey {
        abstract fun shard(): Int

        data class Block(val index: Long) : EntryKey() {
            override fun shard(): Int = ((index * 0x9E3779B97F4A7C15UL.toLong()).toInt()) and (L1_SHARDS - 1)
        }

        data class SubBlock(val index: Long) : EntryKey() {
            override fun shard(): Int =
                (((index * 0xBF58476D1CE4E5B9UL.toLong()) xor 0x5555AAAAL).toInt()) and (L1_SHARDS - 1)
        }
    }

    private class L1Shard(private val budgetBytes: Int) {
        private val lock = ReentrantLock()
        private val map = LinkedHashMap<EntryKey, ByteArray>(16, 0.75f, true)
        private var usedBytes = 0

        fun get(key: EntryKey): ByteArray? = lock.withLock { map[key] }

        fun contains(key: EntryKey): Boolean = lock.withLock { map.containsKey(key) }

        fun put(key: EntryKey, data: ByteArray) = lock.withLock {
            val prev = map.put(key, data)
            if (prev != null) usedBytes -= prev.size
            usedBytes += data.size
            val it = map.entries.iterator()
            while (usedBytes > budgetBytes && map.size > 1 && it.hasNext()) {
                val entry = it.next()
                if (entry.key == key) continue
                usedBytes -= entry.value.size
                it.remove()
            }
        }
    }

    private class Flight {
        private val latch = CountDownLatch(1)
        @Volatile private var data: ByteArray? = null
        @Volatile private var error: Throwable? = null

        fun complete(bytes: ByteArray) {
            data = bytes
            latch.countDown()
        }

        fun fail(t: Throwable) {
            error = t
            latch.countDown()
        }

        fun await(): ByteArray {
            latch.await()
            error?.let { throw it }
            return data ?: throw IOException("In-flight read produced no data")
        }
    }

    private class FlightShard {
        private val lock = ReentrantLock()
        private val flights = HashMap<EntryKey, Flight>()

        fun claim(key: EntryKey): Pair<Flight, Boolean> = lock.withLock {
            val existing = flights[key]
            if (existing != null) {
                existing to false
            } else {
                val created = Flight()
                flights[key] = created
                created to true
            }
        }

        fun release(key: EntryKey, flight: Flight) = lock.withLock {
            if (flights[key] === flight) {
                flights.remove(key)
            }
        }
    }

    private class L2Store(
        private val sparseFile: File,
        private val bitsFile: File,
        private val fileSize: Long,
        private val blockSize: Int,
        private val syncIntervalBlocks: Int,
        private val raf: RandomAccessFile,
        private val readyBits: ByteArray,
    ) : java.io.Closeable {
        private val lock = ReentrantLock()
        private val channel: FileChannel = raf.channel
        private var dirtySinceSync = 0

        fun isBlockReady(blockIdx: Int): Boolean = lock.withLock {
            SparseBitsFormat.isBitSet(readyBits, blockIdx)
        }

        fun readBlock(blockIdx: Int): ByteArray? = lock.withLock {
            if (!SparseBitsFormat.isBitSet(readyBits, blockIdx)) return null
            val offset = blockIdx.toLong() * blockSize.toLong()
            if (offset >= fileSize) return null
            val len = min(blockSize.toLong(), fileSize - offset).toInt()
            val out = ByteArray(len)
            val buf = ByteBuffer.wrap(out)
            var pos = offset
            while (buf.hasRemaining()) {
                val n = channel.read(buf, pos)
                if (n <= 0) throw EOFException("Unexpected EOF reading sparse L2 at $pos")
                pos += n.toLong()
            }
            out
        }

        fun writeBlock(blockIdx: Int, data: ByteArray) = lock.withLock {
            val offset = blockIdx.toLong() * blockSize.toLong()
            val buf = ByteBuffer.wrap(data)
            var pos = offset
            while (buf.hasRemaining()) {
                pos += channel.write(buf, pos).toLong()
            }
            SparseBitsFormat.setBit(readyBits, blockIdx)
            dirtySinceSync++
            if (dirtySinceSync >= syncIntervalBlocks) {
                // Crash-safety invariant: fdatasync(.sparse) BEFORE atomic `.bits` commit.
                channel.force(false)
                SparseBitsFormat.saveAtomic(bitsFile, blockSize, fileSize, readyBits)
                dirtySinceSync = 0
            }
        }

        fun flushBits() {
            lock.withLock {
                if (dirtySinceSync == 0) return
                channel.force(false)
                SparseBitsFormat.saveAtomic(bitsFile, blockSize, fileSize, readyBits)
                dirtySinceSync = 0
            }
        }

        fun physicalBytes(): Long = lock.withLock {
            SparseBitsFormat.popcount(readyBits) * blockSize.toLong()
        }

        override fun close() {
            lock.withLock {
                runCatching { flushBits() }
                runCatching { raf.close() }
            }
        }

        companion object {
            fun open(
                cacheDir: File,
                stem: String,
                fileSize: Long,
                blockSize: Int,
                syncIntervalBlocks: Int,
            ): L2Store {
                cacheDir.mkdirs()
                val sparseFile = File(cacheDir, "$stem.sparse")
                val bitsFile = File(cacheDir, "$stem.bits")
                val expectedBitmapLen = SparseBitsFormat.bitmapByteLen(
                    SparseBitsFormat.blockCount(fileSize, blockSize),
                )

                val loaded = if (sparseFile.isFile) {
                    SparseBitsFormat.loadChecked(bitsFile, blockSize, fileSize)
                } else {
                    null
                }

                return if (loaded != null) {
                    val raf = RandomAccessFile(sparseFile, "rw")
                    L2Store(sparseFile, bitsFile, fileSize, blockSize, syncIntervalBlocks, raf, loaded)
                } else {
                    // Fail-closed: drop any stale/corrupt `.bits` and recreate sparse file cleanly.
                    bitsFile.delete()
                    val raf = RandomAccessFile(sparseFile, "rw")
                    raf.setLength(0L)
                    raf.setLength(fileSize)
                    L2Store(
                        sparseFile,
                        bitsFile,
                        fileSize,
                        blockSize,
                        syncIntervalBlocks,
                        raf,
                        ByteArray(expectedBitmapLen),
                    )
                }
            }
        }
    }

    companion object {
        const val DEFAULT_BLOCK_SIZE: Int = 512 * 1024
        const val DEFAULT_HEADER_SUB_BLOCK_SIZE: Int = 64 * 1024
        const val DEFAULT_L1_BYTES: Int = 32 * 1024 * 1024
        const val DEFAULT_L2_QUOTA_BYTES: Long = 1024L * 1024L * 1024L
        const val L1_SHARDS: Int = 16
    }
}
