package com.inkvault.remote.smb

import com.inkvault.remote.core.CredentialExpiredException
import com.inkvault.remote.core.RetryPolicy
import com.inkvault.remote.core.TransportAuthException
import com.inkvault.remote.core.TransportInvalidator
import com.inkvault.remote.core.TransportPermanentException
import com.inkvault.remote.core.withBoundedRetryBlocking
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.share.DiskShare
import com.inkvault.model.RemotePerfRuntime
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.EnumSet

/**
 * SMBJ-backed [SmbTransport]. SMB3 only by default (3.0 through 3.1.1): SMB 2.1 has no
 * encryption, so a dialect that cannot be encrypted cannot be required-encrypted — and
 * SMBJ's dialect enum has no SMB1 constant at all, so SMB1 negotiation is impossible by
 * construction, not by flag.
 *
 * Persistent file handles: opened files are cached per remotePath for the life of the active
 * share session so steady-state paged reads send only SMB2 READ requests (no per-read
 * CREATE + QUERY_INFO + CLOSE round trips). Handles are torn down outside the lock on
 * reconnect, [invalidate], or [close]. On reconnect, file size is re-verified against the
 * initial baseline so mid-read file replacement still fails closed.
 */
class SmbjTransport(
    private val location: SmbLocation,
    private val credentials: SmbCredentialStore,
    private val credentialAlias: String,
    private val connector: SmbConnector = SmbjConnector(location),
    private val retryPolicy: RetryPolicy = RetryPolicy(maxAttempts = RECONNECT_ATTEMPTS),
) : SmbTransport, TransportInvalidator {

    private data class CachedHandle(
        val connection: SmbConnection,
        val handle: RemoteFileHandle,
        val sizeBytes: Long,
    )

    private val guard = Any()
    private var connection: SmbConnection? = null
    private val openHandles = HashMap<String, CachedHandle>()
    private var authFailure: IOException? = null
    private var closed = false
    private var establishTask: EstablishTask? = null
    private var staleCredentials = false

    private fun connectedShare(): SmbConnection {
        while (true) {
            var mine = false
            val task = synchronized(guard) {
                if (closed) throw IOException("transport closed")
                authFailure?.let { throw IOException(AUTH_LATCH_MESSAGE, it) }
                connection?.let { return it }
                val inFlight = establishTask
                if (inFlight != null) {
                    inFlight
                } else {
                    mine = true
                    EstablishTask().also { establishTask = it }
                }
            }
            if (mine) {
                finishEstablish(task)
            } else {
                task.awaitEstablished()
            }
        }
    }

    private fun finishEstablish(task: EstablishTask) {
        var password: CharArray? = null
        try {
            password = if (location.isGuest) {
                CharArray(0)
            } else {
                storedPassword(credentials, credentialAlias)
            }
            installEstablished(connectIsolated(connector, password))
            synchronized(guard) { staleCredentials = false }
        } catch (e: IOException) {
            val typed = mapConnectFailure(e, location.host, credentialAlias) {
                synchronized(guard) { staleCredentials }
            }
            if (isLatchableConnectFailure(typed)) {
                synchronized(guard) {
                    if (authFailure == null) {
                        authFailure = typed
                    }
                }
            }
            throw typed
        } finally {
            password?.fill(Char.MIN_VALUE)
            synchronized(guard) {
                if (establishTask === task) establishTask = null
            }
            task.complete()
        }
    }

    private fun installEstablished(established: SmbConnection): SmbConnection {
        var spare: SmbConnection? = null
        var failure: IOException? = null
        var winner: SmbConnection? = null
        synchronized(guard) {
            val latched = authFailure
            val current = connection
            when {
                closed -> {
                    spare = established
                    failure = IOException("transport closed")
                }
                latched != null -> {
                    spare = established
                    failure = IOException(AUTH_LATCH_MESSAGE, latched)
                }
                current != null -> {
                    spare = established
                    winner = current
                }
                else -> connection = established
            }
        }
        spare?.let { runCatching { it.close() } }
        failure?.let { throw it }
        return winner ?: established
    }

    /**
     * Returns an open persistent handle for [remotePath] on [share], opening it lazily once.
     * Concurrent opens for the same path race safely: the loser's handle closes outside [guard].
     */
    private fun acquireHandle(share: SmbConnection, remotePath: String): CachedHandle {
        synchronized(guard) {
            val existing = openHandles[remotePath]
            if (existing != null && existing.connection === share) {
                return existing
            }
        }
        val (handle, size) = smbOpenHandle(share, remotePath, credentialAlias) {
            synchronized(guard) { staleCredentials = true }
        }
        val fresh = CachedHandle(share, handle, size)
        var spare: RemoteFileHandle? = null
        var winner: CachedHandle = fresh
        var failure: IOException? = null
        synchronized(guard) {
            when {
                closed -> {
                    spare = handle
                    failure = IOException("transport closed")
                }
                connection !== share -> {
                    spare = handle
                    failure = IOException("smb session replaced during open")
                }
                else -> {
                    val existing = openHandles[remotePath]
                    if (existing != null && existing.connection === share) {
                        spare = handle
                        winner = existing
                    } else {
                        openHandles[remotePath] = fresh
                    }
                }
            }
        }
        spare?.let { runCatching { it.close() } }
        failure?.let { throw it }
        return winner
    }

    private fun dropForReconnect(failed: SmbConnection) {
        val handlesToClose = ArrayList<RemoteFileHandle>()
        val stale = synchronized(guard) {
            val it = openHandles.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.connection === failed) {
                    handlesToClose.add(entry.value.handle)
                    it.remove()
                }
            }
            if (connection === failed) {
                connection.also { connection = null }
            } else {
                null
            }
        }
        for (h in handlesToClose) {
            runCatching { h.close() }
        }
        if (stale != null) {
            runCatching { stale.close() }
        }
    }

    override fun sizeBytes(remotePath: String): Long {
        return reconnecting { share ->
            acquireHandle(share, remotePath).sizeBytes
        }
    }

    override fun readAt(remotePath: String, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "negative offset: $offset" }
        require(length >= 0) { "negative length: $length" }
        if (length == 0) return ByteArray(0)
        // Pin file size on first attempt; if a transient error forces a reconnect, the fresh
        // handle's size is checked against this baseline so replaced files fail closed without
        // paying a per-read STAT on steady-state reads.
        var baselineSize: Long? = null
        return reconnecting { share ->
            val cached = acquireHandle(share, remotePath)
            val baseline = baselineSize
            if (baseline == null) {
                baselineSize = cached.sizeBytes
            } else if (cached.sizeBytes != baseline) {
                throw TransportPermanentException("smb file changed during read: $remotePath")
            }
            val chunkBytes = RemotePerfRuntime.current.smbBufferBytes(
                encrypted = location.securityMode == SmbSecurityMode.ENCRYPTED_SMB3,
            )
            smbReadFromHandle(cached.handle, remotePath, offset, length, credentialAlias, chunkBytes) {
                synchronized(guard) { staleCredentials = true }
            }
        }
    }

    override fun listDir(remotePath: String): List<SmbEntry> {
        return reconnecting { share ->
            listShareEntries(share, remotePath, credentialAlias) {
                synchronized(guard) { staleCredentials = true }
            }
        }
    }

    private inline fun <T> reconnecting(
        crossinline op: (SmbConnection) -> T,
    ): T {
        var share = connectedShare()
        try {
            return withBoundedRetryBlocking(retryPolicy, onRetry = { _, _ ->
                dropForReconnect(share)
                share = connectedShare()
            }) { op(share) }
        } catch (e: IOException) {
            if (e is CredentialExpiredException) dropForReconnect(share)
            throw e
        }
    }

    override fun close() {
        val handlesToClose: List<RemoteFileHandle>
        val stale = synchronized(guard) {
            closed = true
            handlesToClose = openHandles.values.map { it.handle }
            openHandles.clear()
            connection.also { connection = null }
        }
        for (h in handlesToClose) {
            runCatching { h.close() }
        }
        if (stale != null) {
            runCatching { stale.close() }
        }
    }

    override fun invalidate() {
        val handlesToClose: List<RemoteFileHandle>
        val stale = synchronized(guard) {
            handlesToClose = openHandles.values.map { it.handle }
            openHandles.clear()
            connection.also { connection = null }
        }
        for (h in handlesToClose) {
            runCatching { h.close() }
        }
        if (stale != null) {
            runCatching { stale.close() }
        }
    }

    companion object {
        internal const val AUTH_LATCH_MESSAGE = "smb authentication failed"

        /** Reconnect-once ceiling, preserved: one initial try plus one reconnect. */
        private const val RECONNECT_ATTEMPTS = 2
    }

    private class EstablishTask {
        private val done = java.util.concurrent.CountDownLatch(1)

        fun complete() {
            done.countDown()
        }

        fun awaitEstablished() {
            try {
                done.await()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted while connecting", e)
            }
        }
    }
}

class SmbjConnector(private val location: SmbLocation) : SmbConnector {

    @Suppress("TooGenericExceptionCaught")
    override fun connect(password: CharArray): SmbConnection {
        val config = SmbConfigFactory.build(location.securityMode)
        val created = SMBClient(config)
        try {
            val connection = created.connect(location.host, location.port)
            val authContext = if (location.isGuest) {
                AuthenticationContext.guest()
            } else {
                AuthenticationContext(location.username, password, null)
            }
            val session = connection.authenticate(authContext)
            val share = session.connectShare(location.share) as DiskShare
            return SmbjConnection(share, created)
        } catch (e: IOException) {
            runCatching { created.close() }
            throw e
        } catch (e: RuntimeException) {
            runCatching { created.close() }
            throw IOException("smb connect failed", e)
        }
    }
}

private class SmbjConnection(
    private val share: DiskShare,
    private val client: SMBClient,
) : SmbConnection {

    override fun openFile(remotePath: String): RemoteFileHandle {
        val file = share.openFile(
            remotePath.replace('/', '\\'),
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        return SmbjFileHandle(file)
    }

    override fun listDir(remotePath: String): List<SmbEntry> {
        return mapSmbEntries(share.list(wireDir(remotePath)))
    }

    private fun wireDir(remotePath: String): String =
        remotePath.replace('/', '\\').trimStart(WIRE_SEPARATOR)

    override fun close() {
        runCatching { share.close() }
        runCatching { client.close() }
    }
}

private class SmbjFileHandle(
    private val file: com.hierynomus.smbj.share.File,
) : RemoteFileHandle {

    override val length: Long get() = file.fileInformation.standardInformation.endOfFile
    override val supportsParallelRead: Boolean = true

    override fun read(buffer: ByteArray, fileOffset: Long, bufferOffset: Int, length: Int): Int =
        file.read(buffer, fileOffset, bufferOffset, length)

    override fun close() {
        runCatching { file.close() }
    }
}

internal fun storedPassword(credentials: SmbCredentialStore, credentialAlias: String): CharArray {
    try {
        return credentials.retrieve(credentialAlias)
            ?: throw TransportAuthException("no stored credentials for $credentialAlias")
    } catch (e: GeneralSecurityException) {
        throw TransportAuthException("stored credentials unreadable", e)
    }
}

internal fun listShareEntries(
    share: SmbConnection,
    remotePath: String,
    credentialAlias: String? = null,
    markStaleCredentials: () -> Unit = {},
): List<SmbEntry> {
    try {
        return share.listDir(remotePath)
    } catch (e: SMBApiException) {
        throw mapSmbReadFailure("smb list failed", remotePath, e, credentialAlias, markStaleCredentials)
    } catch (e: SMBRuntimeException) {
        throw mapSmbReadFailure("smb list failed", remotePath, e, credentialAlias, markStaleCredentials)
    }
}

private const val WIRE_SEPARATOR = '\\'
internal const val MAX_SMB_ENTRY_NAME_LENGTH = 255
private const val DIRECTORY_ATTRIBUTE_MASK = 0x10L

internal fun mapSmbEntries(
    infos: List<FileIdBothDirectoryInformation>,
): List<SmbEntry> = infos.mapNotNull { info ->
    val name = info.fileName
    if (!isListableName(name)) {
        null
    } else {
        val lastModifiedMs = info.lastWriteTime?.toEpochMillis()?.coerceAtLeast(0L) ?: 0L
        SmbEntry(
            name = name,
            isDirectory = info.fileAttributes and DIRECTORY_ATTRIBUTE_MASK != 0L,
            sizeBytes = info.endOfFile,
            lastModifiedMs = lastModifiedMs,
        )
    }
}

internal fun isListableName(name: String): Boolean {
    if (name.isEmpty() || name == "." || name == "..") return false
    if (name.length > MAX_SMB_ENTRY_NAME_LENGTH) return false
    if (name.contains('/') || name.contains(WIRE_SEPARATOR)) return false
    return true
}
