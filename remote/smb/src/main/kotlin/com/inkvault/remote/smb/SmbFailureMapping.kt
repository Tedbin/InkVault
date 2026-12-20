package com.inkvault.remote.smb

import com.inkvault.remote.core.CredentialExpiredException
import com.inkvault.remote.core.TransportAuthException
import com.inkvault.remote.core.TransportPermanentException
import com.inkvault.remote.core.TransientTransportException
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

/**
 * Failure mapping for the SMB transport, file-private in spirit but top-level in fact:
 * SmbjTransport is at its function budget, and these are pure over their arguments
 * (statuses, paths, credential alias, staleness probes), so they live here where unit
 * tests can also pin the status→type table directly.
 *
 * Cross-call staleness rides in lambdas: a mid-session logon failure marks rotation,
 * and a later connect failure reads it back to tell "wrong from the start" apart.
 */
internal fun mapConnectFailure(
    e: IOException,
    host: String,
    credentialAlias: String?,
    isStaleCredentials: () -> Boolean,
): IOException {
    val status = firstSmbStatus(e)
    if (status == NtStatus.STATUS_LOGON_FAILURE) {
        return if (isStaleCredentials()) {
            CredentialExpiredException("smb credentials rejected for $host", e, credentialAlias)
        } else {
            TransportAuthException("smb authentication failed for $host", e)
        }
    }
    if (status == NtStatus.STATUS_ACCESS_DENIED) {
        return TransportAuthException("smb authentication failed for $host", e)
    }
    if (hasSmbCause<SMB2GuestSigningRequiredException>(e) || hasSmbCause<SSLException>(e)) {
        return TransportPermanentException("smb security refused for $host", e)
    }
    return e
}

/**
 * Returns true only for authentication or permanent security failures that must be latched to
 * avoid locking out a NAS account. Transient I/O errors, timeouts, and thread interrupts must
 * never be latched (issue #17).
 */
internal fun isLatchableConnectFailure(error: IOException): Boolean =
    error is TransportAuthException ||
        error is CredentialExpiredException ||
        error is TransportPermanentException

internal fun firstSmbStatus(e: Throwable): NtStatus? {
    var cause: Throwable? = e
    while (cause != null) {
        if (cause is SMBApiException) return cause.status
        cause = cause.cause
    }
    return null
}

internal inline fun <reified T : Throwable> hasSmbCause(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is T) return true
        cause = cause.cause
    }
    return false
}

/**
 * Types an unchecked SMBJ failure at the only site that sees the NT status. A
 * mid-session logon failure is rotation (the session was good, the password
 * changed); missing objects are missing files; denied handles are permissions —
 * none retry. Everything else is a dead socket or session and earns the retry.
 */
internal fun mapSmbReadFailure(
    message: String,
    remotePath: String,
    e: Throwable,
    credentialAlias: String?,
    markStaleCredentials: () -> Unit,
): IOException {
    val typed: IOException? = when (firstSmbStatus(e)) {
        NtStatus.STATUS_LOGON_FAILURE -> {
            markStaleCredentials()
            CredentialExpiredException("smb credentials rejected for $remotePath", e, credentialAlias)
        }
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
        NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
        NtStatus.STATUS_NO_SUCH_FILE,
        NtStatus.STATUS_BAD_NETWORK_NAME,
        NtStatus.STATUS_NOT_FOUND,
        -> FileNotFoundException("smb object not found: $remotePath").apply { initCause(e) }
        NtStatus.STATUS_ACCESS_DENIED ->
            TransportPermanentException("smb access denied: $remotePath", e)
        else -> null
    }
    return typed ?: TransientTransportException(message, e)
}

/**
 * Opens one persistent [RemoteFileHandle] and captures its byte length in one trip.
 * If querying length throws, the handle is closed immediately so no server-side handle leaks.
 */
@Suppress("TooGenericExceptionCaught")
internal fun smbOpenHandle(
    share: SmbConnection,
    remotePath: String,
    credentialAlias: String?,
    markStaleCredentials: () -> Unit,
): Pair<RemoteFileHandle, Long> {
    var handle: RemoteFileHandle? = null
    try {
        handle = share.openFile(remotePath)
        val size = handle.length
        return handle to size
    } catch (e: Exception) {
        handle?.let { runCatching { it.close() } }
        if (e is InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("smb open failed", e)
        }
        throw e as? IOException ?: mapSmbReadFailure(
            "smb open failed",
            remotePath,
            e,
            credentialAlias,
            markStaleCredentials,
        )
    }
}

/**
 * Reads [length] bytes at [offset] from an already-open persistent [RemoteFileHandle].
 * SMB2/3 READ requests carry an explicit offset on the wire, so concurrent pread-style calls
 * over one open handle do not share mutable stream position.
 */
@Suppress("TooGenericExceptionCaught")
internal fun smbReadFromHandle(
    handle: RemoteFileHandle,
    remotePath: String,
    offset: Long,
    length: Int,
    credentialAlias: String?,
    markStaleCredentials: () -> Unit,
): ByteArray {
    try {
        return drainSmbHandle(handle, offset, length)
    } catch (e: Exception) {
        if (e is InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("smb read failed", e)
        }
        throw e as? IOException ?: mapSmbReadFailure(
            "smb read failed",
            remotePath,
            e,
            credentialAlias,
            markStaleCredentials,
        )
    }
}

// SMBJ's failure surface is unchecked by design: Share.receive rethrows a dead socket as
// SMBRuntimeException and an invalidated session or server-closed file as SMBApiException,
// both RuntimeException. The seam promises IOException, and the retry only sees
// IOException — so the unchecked surface is wrapped here, where the SMBJ calls happen.
@Suppress("TooGenericExceptionCaught")
internal fun smbReadLength(
    share: SmbConnection,
    remotePath: String,
    credentialAlias: String?,
    markStaleCredentials: () -> Unit,
): Long {
    try {
        share.openFile(remotePath).use { return it.length }
    } catch (e: IOException) {
        throw e
    } catch (e: RuntimeException) {
        throw mapSmbReadFailure("smb stat failed", remotePath, e, credentialAlias, markStaleCredentials)
    }
}

@Suppress("TooGenericExceptionCaught")
internal fun smbReadOnce(
    share: SmbConnection,
    remotePath: String,
    offset: Long,
    length: Int,
    credentialAlias: String?,
    markStaleCredentials: () -> Unit,
): ByteArray {
    try {
        share.openFile(remotePath).use { file ->
            return drainSmbHandle(file, offset, length)
        }
    } catch (e: Exception) {
        if (e is InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("smb read failed", e)
        }
        throw e as? IOException ?: mapSmbReadFailure(
            "smb read failed",
            remotePath,
            e,
            credentialAlias,
            markStaleCredentials,
        )
    }
}

/** Drains exactly [length] bytes: File.read may return fewer bytes than asked. */
private fun drainSmbHandle(file: RemoteFileHandle, offset: Long, length: Int): ByteArray {
    val out = ByteArray(length)
    var done = 0
    // A short stream is EOF mid-transfer: transient, safe to resume.
    while (done < length) {
        val got = file.read(out, offset + done, done, length - done)
        if (got <= 0) throw TransientTransportException("short read at $offset ($done of $length bytes)")
        done += got
    }
    return out
}

private val connectThreadCounter = AtomicInteger(0)
private val smbConnectExecutor = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "smb-connect-${connectThreadCounter.incrementAndGet()}").apply { isDaemon = true }
}

/**
 * Runs [SmbConnector.connect] on an isolated daemon thread so cancelling a caller coroutine
 * (via runInterruptible) interrupts only the caller's wait and never poisons SMBJ's shared
 * SequenceWindow / negotiation handshake (issue #17).
 *
 * The caller owns [password]; a defensive copy is made for the background worker and both arrays
 * are zeroed in finally blocks.
 */
internal fun connectIsolated(connector: SmbConnector, password: CharArray): SmbConnection {
    val copy = password.copyOf()
    val future = smbConnectExecutor.submit<SmbConnection> {
        try {
            connector.connect(copy)
        } finally {
            copy.fill(Char.MIN_VALUE)
        }
    }
    try {
        return future.get()
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        // If the handshake still completes after this waiter leaves, close any unconsumed
        // connection only if nobody installed it — the caller will not install it, so schedule
        // cleanup on completion.
        smbConnectExecutor.execute {
            runCatching { future.get().close() }
        }
        throw IOException("interrupted while connecting", e)
    } catch (e: ExecutionException) {
        val failure: Throwable = when (val cause = e.cause) {
            is IOException -> cause
            is Error -> cause
            else -> IOException("smb connect failed", cause ?: e)
        }
        throw failure
    }
}
