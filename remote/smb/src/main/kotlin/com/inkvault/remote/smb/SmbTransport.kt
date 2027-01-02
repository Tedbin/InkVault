package com.inkvault.remote.smb

import java.io.IOException

/**
 * Ranged reads against one remote file. Offset-based, like pread: concurrent calls are
 * independent, which is what lets the decode pool fan pages out without sharing offsets —
 * the same reason LibArchiveSource takes a descriptor factory instead of a descriptor.
 */
interface SmbTransport : AutoCloseable {
    /** Remote file size in bytes. Needed up front: ZIP parsing starts from the tail. */
    @Throws(IOException::class)
    fun sizeBytes(remotePath: String): Long

    /** Exactly [length] bytes from [offset], or IOException on short read. Never partial. */
    @Throws(IOException::class)
    fun readAt(remotePath: String, offset: Long, length: Int): ByteArray

    /**
     * Entries of the directory at [remotePath]: subfolders plus files. Names are base names
     * for display and matching; the folder browser filters them against the container
     * extensions. A missing path throws [IOException].
     */
    @Throws(IOException::class)
    fun listDir(remotePath: String): List<SmbEntry>
}

/**
 * Establishes one authenticated share. Whatever it opens, it closes on failure — a failed
 * logon must not leak the client, socket and reader thread.
 */
interface SmbConnector {
    @Throws(IOException::class)
    fun connect(password: CharArray): SmbConnection
}

/** One open share. The transport opens one file handle per read; handles never escape it. */
interface SmbConnection : AutoCloseable {
    @Throws(IOException::class)
    fun openFile(remotePath: String): RemoteFileHandle

    /** Base-name entries of one directory; hostile names are sieved by the mapper, not here. */
    @Throws(IOException::class)
    fun listDir(remotePath: String): List<SmbEntry>
}

/** A single open remote file: length plus pread-style reads. */
interface RemoteFileHandle : AutoCloseable {
    val length: Long

    /**
     * True when [read] is thread-safe for concurrent disjoint range reads on the same open handle
     * (e.g. SMBJ multi-credit SMB2/3 READ requests).
     */
    val supportsParallelRead: Boolean get() = false

    /**
     * Up to [length] bytes from [fileOffset] into [buffer] at [bufferOffset]; -1 or 0 only
     * at end of file, like InputStream.read.
     */
    @Throws(IOException::class)
    fun read(buffer: ByteArray, fileOffset: Long, bufferOffset: Int, length: Int): Int
}

/** One remote directory entry: a subfolder, or a file with its size and last-modified epoch ms. */
data class SmbEntry(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long = 0L,
)

/**
 * Binds this path-based transport to one file for the shared streaming stack: the same
 * [SeekableReader] serves SMB and FTP once each path has an adapter.
 *
 * The bound file also forwards [TransportInvalidator] when the delegate implements it
 * (SmbjTransport does), so network-change monitoring reaches the live session through
 * the file handle the book owns. Transports without invalidation simply no-op.
 */
fun SmbTransport.bind(remotePath: String): com.inkvault.remote.core.RangeTransport {
    val invalidator = this as? com.inkvault.remote.core.TransportInvalidator
    return object : com.inkvault.remote.core.RangeTransport,
        com.inkvault.remote.core.TransportInvalidator {
        override fun sizeBytes(): Long = this@bind.sizeBytes(remotePath)

        override fun readAt(offset: Long, length: Int): ByteArray =
            this@bind.readAt(remotePath, offset, length)

        // Forwarded: the opener closes the bound file, and the session must die with it.
        override fun close() = this@bind.close()

        override fun invalidate() {
            invalidator?.invalidate()
        }
    }
}
