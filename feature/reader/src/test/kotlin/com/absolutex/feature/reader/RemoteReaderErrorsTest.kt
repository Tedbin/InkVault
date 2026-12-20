package com.absolutex.feature.reader

import com.absolutex.core.ui.AbsxSignalKind
import com.absolutex.remote.core.CredentialExpiredException
import com.absolutex.remote.core.HttpStatusException
import com.absolutex.remote.core.TransientExhaustedException
import com.absolutex.remote.core.TransientTransportException
import com.absolutex.remote.core.TransportAuthException
import com.absolutex.remote.core.ZipDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.util.zip.ZipException

class RemoteReaderErrorsTest {

    @Test
    fun classifyOfflineNetworkErrors() {
        assertEquals(RemoteErrorKind.OFFLINE_NETWORK, classifyRemoteError(UnknownHostException("nas.local")))
        assertEquals(RemoteErrorKind.OFFLINE_NETWORK, classifyRemoteError(NoRouteToHostException("ENETUNREACH")))
        assertEquals(RemoteErrorKind.OFFLINE_NETWORK, classifyRemoteError(IOException("Network is unreachable")))
    }

    @Test
    fun classifyNasUnreachableErrors() {
        assertEquals(RemoteErrorKind.NAS_UNREACHABLE, classifyRemoteError(SocketTimeoutException("read timed out")))
        assertEquals(RemoteErrorKind.NAS_UNREACHABLE, classifyRemoteError(ConnectException("ECONNREFUSED")))
        assertEquals(RemoteErrorKind.NAS_UNREACHABLE, classifyRemoteError(TransientExhaustedException("retries spent")))
        assertEquals(RemoteErrorKind.NAS_UNREACHABLE, classifyRemoteError(TransientTransportException("reset")))
        assertEquals(RemoteErrorKind.NAS_UNREACHABLE, classifyRemoteError(HttpStatusException(503, "unavailable")))
        assertEquals(RemoteErrorKind.NAS_UNREACHABLE, classifyRemoteError(IOException("opaque failure")))
    }

    @Test
    fun classifyAuthExpiredErrors() {
        assertEquals(RemoteErrorKind.AUTH_EXPIRED, classifyRemoteError(CredentialExpiredException("expired")))
        assertEquals(RemoteErrorKind.AUTH_EXPIRED, classifyRemoteError(TransportAuthException("bad login")))
        assertEquals(RemoteErrorKind.AUTH_EXPIRED, classifyRemoteError(HttpStatusException(401, "Unauthorized")))
        assertEquals(RemoteErrorKind.AUTH_EXPIRED, classifyRemoteError(IOException("STATUS_LOGON_FAILURE")))
    }

    @Test
    fun classifyPermissionDeniedErrors() {
        assertEquals(RemoteErrorKind.PERMISSION_DENIED, classifyRemoteError(AccessDeniedException("/share/book.cbz")))
        assertEquals(RemoteErrorKind.PERMISSION_DENIED, classifyRemoteError(SecurityException("denied")))
        assertEquals(RemoteErrorKind.PERMISSION_DENIED, classifyRemoteError(HttpStatusException(403, "Forbidden")))
        assertEquals(RemoteErrorKind.PERMISSION_DENIED, classifyRemoteError(IOException("STATUS_ACCESS_DENIED")))
    }

    @Test
    fun classifyCorruptArchiveErrors() {
        assertEquals(
            RemoteErrorKind.CORRUPT_ARCHIVE,
            classifyRemoteError(ZipDirectory.EocdNotFoundException("no eocd")),
        )
        assertEquals(RemoteErrorKind.CORRUPT_ARCHIVE, classifyRemoteError(EOFException("short read")))
        assertEquals(RemoteErrorKind.CORRUPT_ARCHIVE, classifyRemoteError(ZipException("invalid entry")))
        assertEquals(RemoteErrorKind.CORRUPT_ARCHIVE, classifyRemoteError(HttpStatusException(404, "Not found")))
        assertEquals(RemoteErrorKind.CORRUPT_ARCHIVE, classifyRemoteError(IllegalStateException("bad archive")))
    }

    @Test
    fun classifyWalksWrappedCauseChain() {
        val wrapped = IOException("outer wrapper", CredentialExpiredException("token expired"))
        assertEquals(RemoteErrorKind.AUTH_EXPIRED, classifyRemoteError(wrapped))
    }

    @Test
    fun classifySurvivesCyclicCauseChain() {
        val first = IOException("a")
        val second = IOException("b", first)
        first.initCause(second)
        assertEquals(RemoteErrorKind.NAS_UNREACHABLE, classifyRemoteError(first))
    }

    @Test
    fun remoteErrorSpecsExposeDistinctActionMetadata() {
        val authSpec = remoteErrorSpec(RemoteErrorKind.AUTH_EXPIRED)
        assertTrue(authSpec.requiresReauth)
        assertEquals(R.string.reader_action_sign_in_again, authSpec.primaryActionRes)
        assertEquals(AbsxSignalKind.ALARM, authSpec.signal)

        val offlineSpec = remoteErrorSpec(RemoteErrorKind.OFFLINE_NETWORK)
        assertFalse(offlineSpec.requiresReauth)
        assertEquals(R.string.reader_retry, offlineSpec.primaryActionRes)
        assertEquals(AbsxSignalKind.WARNING, offlineSpec.signal)

        RemoteErrorKind.entries.forEach { kind ->
            val spec = remoteErrorSpec(kind)
            assertEquals(kind, spec.kind)
        }
    }

    @Test
    fun formatTransferRatePillHidesWhenBufferFullOrInactive() {
        assertNull(formatTransferRatePill(bytesPerSecond = 2_000_000L, bufferedPages = 4, targetBufferPages = 4))
        assertNull(formatTransferRatePill(bytesPerSecond = 500_000L, bufferedPages = 6, targetBufferPages = 4))
        assertNull(formatTransferRatePill(bytesPerSecond = 500_000L, bufferedPages = 0, targetBufferPages = 0))
    }

    @Test
    fun formatTransferRatePillFormatsUnitsAndBufferDepth() {
        assertEquals("— · 0/4", formatTransferRatePill(bytesPerSecond = 0L, bufferedPages = -1, targetBufferPages = 4))
        assertEquals("512 B/s · 1/4", formatTransferRatePill(bytesPerSecond = 512L, bufferedPages = 1, targetBufferPages = 4))
        assertEquals(
            "256 KB/s · 2/5",
            formatTransferRatePill(bytesPerSecond = 256L * 1024L, bufferedPages = 2, targetBufferPages = 5),
        )
        assertEquals(
            "2.5 MB/s · 3/6",
            formatTransferRatePill(bytesPerSecond = (2.5 * 1024 * 1024).toLong(), bufferedPages = 3, targetBufferPages = 6),
        )
    }
}
