package com.inkvault.remote.core

import java.io.IOException
import java.util.Locale

/**
 * Renders the first page of a streamed remote PDF ([RemoteOpenResult.ReadyPdf]) into encoded
 * image bytes (JPEG/PNG/WebP). Implementations take ownership of [pdf] and must always close it
 * (even when rendering fails or is cancelled).
 */
fun interface RemotePdfCoverRenderer {
    @Throws(IOException::class)
    suspend fun renderFirstPage(pdf: RemoteOpenResult.ReadyPdf): ByteArray
}

/**
 * Cover bytes behind a server id plus a path — the browse grid's entry point, next to
 * [TransportBookOpener], taking the same `(serverId, path) -> RangeTransport` seam so backends
 * wire one function and both flows share it.
 */
class TransportCoverFetcher(
    private val transports: suspend (serverId: String, path: String) -> RangeTransport,
    private val pdfCoverRenderer: RemotePdfCoverRenderer?,
) {
    constructor(
        transports: suspend (serverId: String, path: String) -> RangeTransport,
    ) : this(transports, null)

    @Throws(IOException::class)
    suspend fun coverBytes(
        serverId: String,
        path: String,
        maxBytes: Long = DEFAULT_COVER_MAX_BYTES,
    ): ByteArray {
        val transport = transports(serverId, path)
        val opened = CoreComicSource.open(
            transport = transport,
            displayName = path.substringAfterLast('/'),
            prefetchHead = true,
        )
        val source = when (opened) {
            is RemoteOpenResult.DownloadRequired ->
                throw IOException("cover needs a full download: ${opened.reason}")
            is RemoteOpenResult.ReadyPdf -> {
                val renderer = pdfCoverRenderer
                if (renderer == null) {
                    opened.close()
                    throw IOException("pdf covers are rendered by the pdf pipeline")
                }
                val bytes = renderer.renderFirstPage(opened)
                if (bytes.isEmpty()) throw IOException("pdf cover is empty")
                if (bytes.size.toLong() > maxBytes) throw IOException("cover too large")
                return bytes
            }
            is RemoteOpenResult.ReadyTextEpub -> {
                opened.close()
                throw IOException("text epub covers are extracted after local caching")
            }
            is RemoteOpenResult.Ready -> opened.source as CoreComicSource
        }
        source.use { return cappedCover(it, maxBytes) }
    }

    @Throws(IOException::class)
    suspend fun companionCoverBytes(
        serverId: String,
        companionPath: String,
        maxBytes: Long = DEFAULT_COVER_MAX_BYTES,
    ): ByteArray {
        require(maxBytes > 0) { "maxBytes must be positive: $maxBytes" }
        val transport = transports(serverId, companionPath)
        transport.use {
            val size = it.sizeBytes()
            if (size <= 0L) throw IOException("companion cover is empty")
            if (size > maxBytes || size > Int.MAX_VALUE) throw IOException("cover too large")
            val bytes = it.readAt(0L, size.toInt())
            if (bytes.isEmpty()) throw IOException("companion cover is empty")
            if (bytes.size.toLong() > maxBytes) throw IOException("cover too large")
            return bytes
        }
    }

    private fun cappedCover(source: CoreComicSource, maxBytes: Long): ByteArray {
        require(maxBytes > 0) { "maxBytes must be positive: $maxBytes" }
        if (source.pages.isEmpty()) throw IOException("archive has no pages")
        val readLimit = minOf(maxBytes, Int.MAX_VALUE.toLong() - 1).toInt() + 1
        return source.openCover().use { cover -> cover.readNBytes(readLimit) }
            .also { bytes -> if (bytes.size.toLong() > maxBytes) throw IOException("cover too large") }
    }

    companion object {
        const val DEFAULT_COVER_MAX_BYTES = 12L * 1024 * 1024

        /** Priority-ordered companion cover file names matched case-insensitively. */
        val COMPANION_COVER_NAMES: List<String> = listOf(
            "cover.jpg",
            "cover.jpeg",
            "cover.png",
            "cover.webp",
            "folder.jpg",
            "folder.jpeg",
            "folder.png",
            "folder.webp",
            "poster.jpg",
            "poster.png",
            "poster.webp",
        )

        /**
         * Returns the highest-priority companion cover name from [siblingNames] preserving its
         * original casing (important on case-sensitive remote shares), or `null` if none match.
         */
        fun findCompanionCover(siblingNames: Iterable<String>): String? {
            val byLower = HashMap<String, String>()
            for (name in siblingNames) {
                val lower = name.lowercase(Locale.ROOT)
                if (lower !in byLower) byLower[lower] = name
            }
            for (candidate in COMPANION_COVER_NAMES) {
                byLower[candidate]?.let { return it }
            }
            return null
        }

        /**
         * Resolves the full remote path of the best companion cover next to [bookPath], or `null`
         * if none of [siblingNames] is a recognized companion cover.
         */
        fun resolveCompanionPath(bookPath: String, siblingNames: Iterable<String>): String? {
            val match = findCompanionCover(siblingNames) ?: return null
            val slash = bookPath.lastIndexOf('/')
            return when {
                slash < 0 -> match
                slash == 0 -> "/$match"
                else -> "${bookPath.substring(0, slash)}/$match"
            }
        }
    }
}
