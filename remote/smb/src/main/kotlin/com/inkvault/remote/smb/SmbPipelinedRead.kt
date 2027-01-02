package com.inkvault.remote.smb

import com.inkvault.remote.core.TransientTransportException
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal const val DEFAULT_PIPELINE_CHUNK_BYTES = 512 * 1024
private const val MIN_PIPELINE_CHUNK_BYTES = 256 * 1024
private const val SMB_READ_HELPER_THREADS = 3

private val readThreadCounter = AtomicInteger(0)
private val smbReadExecutor = Executors.newFixedThreadPool(SMB_READ_HELPER_THREADS) { runnable ->
    Thread(runnable, "smb-read-${readThreadCounter.incrementAndGet()}").apply { isDaemon = true }
}

/**
 * Drains exactly [length] bytes: File.read may return fewer bytes than asked.
 * When [file] supports concurrent pread-style requests and [length] spans multiple SMB chunks,
 * pipelines up to 4 concurrent SMB2/3 READ requests via work-stealing helpers so LAN RTT no
 * longer caps throughput to one in-flight request.
 */
@Suppress("TooGenericExceptionCaught")
internal fun drainSmbHandle(
    file: RemoteFileHandle,
    offset: Long,
    length: Int,
    chunkBytes: Int = DEFAULT_PIPELINE_CHUNK_BYTES,
): ByteArray {
    val out = ByteArray(length)
    val sliceBytes = chunkBytes.coerceAtLeast(MIN_PIPELINE_CHUNK_BYTES)
    if (!file.supportsParallelRead || length <= sliceBytes) {
        drainRange(file, offset, out, 0, length)
        return out
    }
    val sliceCount = (length + sliceBytes - 1) / sliceBytes
    val nextSlice = AtomicInteger(0)
    val firstError = AtomicReference<Throwable?>(null)
    val worker = Runnable {
        var idx = nextSlice.getAndIncrement()
        while (idx < sliceCount && firstError.get() == null) {
            val start = idx * sliceBytes
            val take = minOf(sliceBytes, length - start)
            try {
                drainRange(file, offset + start, out, start, take)
            } catch (t: Throwable) {
                firstError.compareAndSet(null, t)
            }
            idx = nextSlice.getAndIncrement()
        }
    }
    val helperCount = minOf(sliceCount - 1, SMB_READ_HELPER_THREADS)
    val futures = ArrayList<Future<*>>(helperCount)
    repeat(helperCount) { futures.add(smbReadExecutor.submit(worker)) }
    worker.run()
    awaitReadHelpers(futures, firstError)
    firstError.get()?.let { throw it }
    return out
}

private fun drainRange(
    file: RemoteFileHandle,
    offset: Long,
    out: ByteArray,
    bufferOffset: Int,
    length: Int,
) {
    var done = 0
    while (done < length) {
        val got = file.read(out, offset + done, bufferOffset + done, length - done)
        if (got <= 0) {
            throw TransientTransportException("short read at ${offset + done} ($done of $length bytes)")
        }
        done += got
    }
}

private fun awaitReadHelpers(
    futures: List<Future<*>>,
    firstError: AtomicReference<Throwable?>,
) {
    for (future in futures) {
        try {
            future.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            firstError.compareAndSet(null, IOException("interrupted during pipelined smb read", e))
        } catch (e: ExecutionException) {
            firstError.compareAndSet(null, e.cause ?: e)
        }
    }
}
