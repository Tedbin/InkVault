package com.absolutex.remote.core

import java.io.IOException

/**
 * Cover bytes behind a server id plus a path — the browse grid's entry point, next to
 * [TransportBookOpener], taking the same `(serverId, path) -> RangeTransport` seam so backends
 * wire one function and both flows share it.
 */
class TransportCoverFetcher(
    private val transports: suspend (serverId: String, path: String) -> RangeTransport,
) {

    @Throws(IOException::class)
    suspend fun coverBytes(
        serverId: String,
        path: String,
        maxBytes: Long = DEFAULT_COVER_MAX_BYTES,
    ): ByteArray {
        val transport = transports(serverId, path)
        val opened = CoreComicSource.open(transport, path.substringAfterLast('/'))
        val source = when (opened) {
            is RemoteOpenResult.DownloadRequired ->
                throw IOException("cover needs a full download: ${opened.reason}")
            is RemoteOpenResult.ReadyPdf -> {
                opened.close()
                throw IOException("pdf covers are rendered by the pdf pipeline")
            }
            is RemoteOpenResult.Ready -> opened.source as CoreComicSource
        }
        source.use { return cappedCover(it, maxBytes) }
    }

    private fun cappedCover(source: CoreComicSource, maxBytes: Long): ByteArray {
        if (source.pages.isEmpty()) throw IOException("archive has no pages")
        return source.openCover().use { cover -> cover.readNBytes(maxBytes.plus(1).toInt()) }
            .also { bytes -> if (bytes.size.toLong() > maxBytes) throw IOException("cover too large") }
    }

    companion object {
        const val DEFAULT_COVER_MAX_BYTES = 12L * 1024 * 1024
    }
}
