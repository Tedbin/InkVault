package com.inkvault.model

/**
 * Resolved runtime parameters for remote SMB streaming, PDF remote block caching,
 * and remote directory thumbnail generation.
 */
data class RemotePerfConfig(
    /** Unencrypted SMB read buffer size in KiB (`256`, `512`, or `1024`). */
    val smbReadBufferKb: Int = DEFAULT_SMB_READ_BUFFER_KB,
    /** Native PDFium remote LRU block cache ceiling in MiB (`32`, `48`, or `64`). */
    val pdfRemoteCacheMb: Int = DEFAULT_PDF_REMOTE_CACHE_MB,
    /** Native PDFium background prefetch read chunk size in KiB (`256`, `512`, or `1024`). */
    val pdfPrefetchChunkKb: Int = DEFAULT_PDF_PREFETCH_CHUNK_KB,
    /** Concurrent remote directory cover fetches (`2`, `3`, or `4`). */
    val coverConcurrency: Int = DEFAULT_COVER_CONCURRENCY,
) {
    /** Concurrent remote PDF cover streams, bounded to keep peak native memory safe. */
    val pdfCoverConcurrency: Int
        get() = if (coverConcurrency <= 2) 1 else 2

    /** Effective SMB read buffer in bytes; encrypted SMB3 caps at 512 KiB for Conscrypt safety. */
    fun smbBufferBytes(encrypted: Boolean): Int {
        val clampedKb = smbReadBufferKb.coerceIn(MIN_SMB_READ_BUFFER_KB, MAX_SMB_READ_BUFFER_KB)
        val effectiveKb = if (encrypted) minOf(clampedKb, MAX_ENCRYPTED_SMB_BUFFER_KB) else clampedKb
        return effectiveKb * BYTES_PER_KIB
    }

    val pdfRemoteCacheBytes: Long
        get() = pdfRemoteCacheMb.coerceIn(MIN_PDF_REMOTE_CACHE_MB, MAX_PDF_REMOTE_CACHE_MB).toLong() *
            BYTES_PER_MIB

    /** Resident decoded/encoded remote page budget so adjacent prefetched pages aren't evicted. */
    val remotePageResidentBytes: Long
        get() = when {
            pdfRemoteCacheMb >= MAX_PDF_REMOTE_CACHE_MB -> FLAGSHIP_PAGE_RESIDENT_BYTES
            pdfRemoteCacheMb >= DEFAULT_PDF_REMOTE_CACHE_MB -> BALANCED_PAGE_RESIDENT_BYTES
            else -> ENTRY_PAGE_RESIDENT_BYTES
        }

    val pdfPrefetchChunkBytes: Int
        get() = pdfPrefetchChunkKb.coerceIn(MIN_PDF_PREFETCH_CHUNK_KB, MAX_PDF_PREFETCH_CHUNK_KB) *
            BYTES_PER_KIB

    companion object {
        const val BYTES_PER_KIB = 1024
        const val BYTES_PER_MIB = 1024L * 1024L

        const val MIN_SMB_READ_BUFFER_KB = 256
        const val MAX_SMB_READ_BUFFER_KB = 1024
        const val MAX_ENCRYPTED_SMB_BUFFER_KB = 512
        const val DEFAULT_SMB_READ_BUFFER_KB = 512

        const val MIN_PDF_REMOTE_CACHE_MB = 32
        const val MAX_PDF_REMOTE_CACHE_MB = 128
        const val DEFAULT_PDF_REMOTE_CACHE_MB = 64

        const val MIN_PDF_PREFETCH_CHUNK_KB = 256
        const val MAX_PDF_PREFETCH_CHUNK_KB = 1024
        const val DEFAULT_PDF_PREFETCH_CHUNK_KB = 1024

        const val MIN_COVER_CONCURRENCY = 2
        const val MAX_COVER_CONCURRENCY = 4
        const val DEFAULT_COVER_CONCURRENCY = 3

        const val FLAGSHIP_PAGE_RESIDENT_BYTES = 128L * BYTES_PER_MIB
        const val BALANCED_PAGE_RESIDENT_BYTES = 64L * BYTES_PER_MIB
        const val ENTRY_PAGE_RESIDENT_BYTES = 32L * BYTES_PER_MIB

        val SMB_BUFFER_OPTIONS_KB = listOf(256, 512, 1024)
        val PDF_CACHE_OPTIONS_MB = listOf(32, 64, 128)
        val PDF_PREFETCH_OPTIONS_KB = listOf(256, 512, 1024)
        val COVER_CONCURRENCY_OPTIONS = listOf(2, 3, 4)

        val Default = RemotePerfConfig()
    }
}

private const val FLAGSHIP_RAM_BYTES = 10L * 1024L * 1024L * 1024L
private const val MIDRANGE_RAM_BYTES = 6L * 1024L * 1024L * 1024L
private const val FLAGSHIP_COVER_CONCURRENCY = 4
private const val MIDRANGE_COVER_CONCURRENCY = 3

/**
 * Computes safe, hardware-aware remote streaming & thumbnail defaults from device RAM and CPU cores:
 * - Flagship (>= 10 GiB RAM): 1 MiB SMB buffer, 64 MiB PDF cache, 1 MiB prefetch, 4-way covers.
 * - Mid-range (6–10 GiB RAM): 512 KiB SMB buffer, 48 MiB PDF cache, 1 MiB prefetch, 3-way covers.
 * - Entry (< 6 GiB RAM): 256 KiB SMB buffer, 32 MiB PDF cache, 512 KiB prefetch, 2-way covers.
 */
fun recommendedRemotePerfConfig(
    totalRamBytes: Long,
    cpuCores: Int = Runtime.getRuntime().availableProcessors(),
): RemotePerfConfig {
    val maxCoresConcurrency = cpuCores.coerceIn(
        RemotePerfConfig.MIN_COVER_CONCURRENCY,
        RemotePerfConfig.MAX_COVER_CONCURRENCY,
    )
    return when {
        totalRamBytes >= FLAGSHIP_RAM_BYTES -> RemotePerfConfig(
            smbReadBufferKb = RemotePerfConfig.MAX_SMB_READ_BUFFER_KB,
            pdfRemoteCacheMb = RemotePerfConfig.MAX_PDF_REMOTE_CACHE_MB,
            pdfPrefetchChunkKb = RemotePerfConfig.MAX_PDF_PREFETCH_CHUNK_KB,
            coverConcurrency = minOf(FLAGSHIP_COVER_CONCURRENCY, maxCoresConcurrency),
        )
        totalRamBytes >= MIDRANGE_RAM_BYTES -> RemotePerfConfig(
            smbReadBufferKb = RemotePerfConfig.DEFAULT_SMB_READ_BUFFER_KB,
            pdfRemoteCacheMb = RemotePerfConfig.DEFAULT_PDF_REMOTE_CACHE_MB,
            pdfPrefetchChunkKb = RemotePerfConfig.MAX_PDF_PREFETCH_CHUNK_KB,
            coverConcurrency = minOf(MIDRANGE_COVER_CONCURRENCY, maxCoresConcurrency),
        )
        else -> RemotePerfConfig(
            smbReadBufferKb = RemotePerfConfig.MIN_SMB_READ_BUFFER_KB,
            pdfRemoteCacheMb = RemotePerfConfig.MIN_PDF_REMOTE_CACHE_MB,
            pdfPrefetchChunkKb = RemotePerfConfig.DEFAULT_SMB_READ_BUFFER_KB,
            coverConcurrency = RemotePerfConfig.MIN_COVER_CONCURRENCY,
        )
    }
}

/**
 * Process-wide atomic holder bridging DataStore [AppPrefs] to lower-level SMB and cover layers
 * without pulling Android/DataStore dependencies into transport modules.
 */
object RemotePerfRuntime {
    @Volatile
    var current: RemotePerfConfig = RemotePerfConfig.Default
        private set

    fun update(config: RemotePerfConfig) {
        current = config
    }
}
