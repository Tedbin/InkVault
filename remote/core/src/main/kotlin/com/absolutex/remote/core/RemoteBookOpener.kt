package com.absolutex.remote.core

import com.absolutex.source.ComicSource
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Opens a remote book behind an `absolutex-remote://<serverId>/<path>` Uri.
 *
 * Implemented by the backend lane once transports merge: resolving a server id takes the
 * server list, its secrets and a backend transport (SMB/FTP), none of which live in this
 * transport-agnostic module. [TransportBookOpener] below is the backend-agnostic shape —
 * backends supply the `(serverId, path) -> RangeTransport` function and Hilt binds it where
 * Hilt exists (this module is plain JVM). Transport failures (unreachable, auth) throw
 * IOException for the reader's generic error path; only unsupported container formats return
 * [RemoteOpenResult.DownloadRequired].
 */
interface RemoteBookOpener {
    /**
     * Opens the book behind [uri]. Suspending: resolving the server id reads the server
     * list (DataStore), so callers must not call this on the main thread — the reader
     * calls it from its open coroutine, same as every other open path.
     */
    @Throws(java.io.IOException::class)
    suspend fun open(uri: String): RemoteOpenResult
}

/** Where an `absolutex-remote://` Uri points: which server, which path, which file name. */
data class RemoteLocation(val serverId: String, val path: String, val displayName: String)

/** Either a streaming source (ZIP/CBZ or PDF), or a download-required verdict for solid formats. */
sealed interface RemoteOpenResult {
    /** ZIP/CBZ streaming source plus the identity shared with a local copy of the same file. */
    data class Ready(
        val source: ComicSource,
        val identity: String,
        val displayName: String,
        val sizeBytes: Long,
    ) : RemoteOpenResult

    /**
     * Remote PDF backed by a block-cached [SeekableReader] so PDFium can stream pages on demand
     * via `FPDF_FILEACCESS` without downloading the whole file first.
     */
    data class ReadyPdf(
        val reader: SeekableReader,
        val transport: RangeTransport,
        val identity: String,
        val displayName: String,
        val sizeBytes: Long,
    ) : RemoteOpenResult, Closeable {
        override fun close() {
            reader.evictAll()
            runCatching { transport.close() }
        }
    }

    /**
     * Reflowable text EPUB: small enough that the caller caches it locally (L2/temp file) and
     * hands it straight to `TextEpubBook` without bridging WebView across C-ABI.
     */
    data class ReadyTextEpub(
        val transport: RangeTransport,
        val identity: String,
        val displayName: String,
        val sizeBytes: Long,
    ) : RemoteOpenResult, Closeable {
        override fun close() {
            runCatching { transport.close() }
        }
    }

    /** CBR/CB7/CBT (and other non-seekable formats): random access needs a full-file index. */
    data class DownloadRequired(val reason: String) : RemoteOpenResult
}

/** Scheme for remote book Uris. */
const val REMOTE_URI_SCHEME = "absolutex-remote"

/**
 * Backend-agnostic opener: parses the Uri, prefers an existing readable local offline copy when
 * [offlineFileFor] supplies one (keeping the logical `absolutex-remote://` identity unchanged),
 * and otherwise asks the backend for the file's transport. One transport per open call —
 * transports are cheap (SMB/FTP connect lazily) and never shared across books.
 */
class TransportBookOpener(
    private val transports: suspend (serverId: String, path: String) -> RangeTransport,
    private val offlineFileFor: suspend (uri: String) -> File? = { null },
) : RemoteBookOpener {

    /** Preserves trailing-lambda compatibility for `TransportBookOpener { serverId, path -> ... }`. */
    constructor(
        transports: suspend (serverId: String, path: String) -> RangeTransport,
    ) : this(transports, { null })

    override suspend fun open(uri: String): RemoteOpenResult {
        val location = parseRemoteUri(uri)
        val offlineFile = offlineFileFor(uri)
        if (offlineFile != null && offlineFile.isFile && offlineFile.canRead()) {
            return CoreComicSource.open(LocalFileRangeTransport(offlineFile), location.displayName)
        }
        val transport = transports(location.serverId, location.path)
        return CoreComicSource.open(transport, location.displayName)
    }
}

/** Positional read-only [RangeTransport] over a local offline file so zero network I/O runs. */
private class LocalFileRangeTransport(file: File) : RangeTransport {
    private val channel: FileChannel = FileChannel.open(file.toPath(), StandardOpenOption.READ)

    override fun sizeBytes(): Long = channel.size()

    override fun readAt(offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "negative offset: $offset" }
        require(length >= 0) { "negative length: $length" }
        if (length == 0) return ByteArray(0)
        val buffer = ByteBuffer.allocate(length)
        var at = offset
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, at)
            if (read < 0) {
                throw EOFException("short read: ${buffer.position()} of $length bytes at $offset")
            }
            at += read.toLong()
        }
        return buffer.array()
    }

    override fun close() {
        channel.close()
    }
}

/** Parses `absolutex-remote://<serverId>/<path>`; anything else is a caller bug, not IO. */
fun parseRemoteUri(uri: String): RemoteLocation {
    val parsed = parseUri(uri)
    if (parsed.scheme != REMOTE_URI_SCHEME) {
        throw IllegalArgumentException("remote uri must use $REMOTE_URI_SCHEME: $uri")
    }
    val serverId = parsed.authority
    val path = decode(parsed.rawPath.orEmpty())
    val displayName = path.substringAfterLast('/')
    if (serverId.isNullOrBlank() || displayName.isEmpty()) {
        throw IllegalArgumentException("remote uri needs a server and a file: $uri")
    }
    return RemoteLocation(serverId, path, displayName)
}

/**
 * Builds an `absolutex-remote://<serverId>/<path>` Uri from a server id and an
 * absolute file path — the inverse of [parseRemoteUri].
 */
fun encodeRemoteUri(serverId: String, path: String): String {
    require(serverId.matches(Regex("[A-Za-z0-9._~-]+"))) {
        "remote uri needs a plain server id: $serverId"
    }
    require(path.startsWith("/")) { "remote path must be absolute: $path" }
    val encoded = path.split('/').joinToString("/") { encodeSegment(it) }
    return "$REMOTE_URI_SCHEME://$serverId$encoded"
}

private fun encodeSegment(segment: String): String =
    java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

private fun decode(segment: String): String =
    runCatching { java.net.URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)

private fun parseUri(uri: String): java.net.URI {
    try {
        return java.net.URI(uri)
    } catch (e: java.net.URISyntaxException) {
        throw IllegalArgumentException("bad remote uri: $uri", e)
    }
}
