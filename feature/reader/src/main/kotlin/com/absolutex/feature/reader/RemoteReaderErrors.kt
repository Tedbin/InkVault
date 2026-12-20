package com.absolutex.feature.reader

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NoAccounts
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.absolutex.core.ui.AbsxSignalDot
import com.absolutex.core.ui.AbsxSignalKind
import com.absolutex.core.ui.Ink
import com.absolutex.remote.core.CredentialExpiredException
import com.absolutex.remote.core.HttpStatusException
import com.absolutex.remote.core.TransientExhaustedException
import com.absolutex.remote.core.TransientTransportException
import com.absolutex.remote.core.TransportAuthException
import com.absolutex.remote.core.ZipDirectory
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.zip.ZipException

/** Actionable remote-reading failure categories surfaced in the reader error state. */
enum class RemoteErrorKind {
    OFFLINE_NETWORK,
    NAS_UNREACHABLE,
    AUTH_EXPIRED,
    PERMISSION_DENIED,
    CORRUPT_ARCHIVE,
}

/** Localized copy and visual signal metadata for a [RemoteErrorKind]. */
data class RemoteErrorSpec(
    val kind: RemoteErrorKind,
    @StringRes val titleRes: Int,
    @StringRes val bodyRes: Int,
    @StringRes val primaryActionRes: Int,
    val signal: AbsxSignalKind,
    val requiresReauth: Boolean,
)

/** Returns the localized strings and micro-signal metadata for [kind]. */
fun remoteErrorSpec(kind: RemoteErrorKind): RemoteErrorSpec = when (kind) {
    RemoteErrorKind.OFFLINE_NETWORK -> RemoteErrorSpec(
        kind = kind,
        titleRes = R.string.reader_error_offline_title,
        bodyRes = R.string.reader_error_offline_body,
        primaryActionRes = R.string.reader_retry,
        signal = AbsxSignalKind.WARNING,
        requiresReauth = false,
    )
    RemoteErrorKind.NAS_UNREACHABLE -> RemoteErrorSpec(
        kind = kind,
        titleRes = R.string.reader_error_nas_unreachable_title,
        bodyRes = R.string.reader_error_nas_unreachable_body,
        primaryActionRes = R.string.reader_retry,
        signal = AbsxSignalKind.WARNING,
        requiresReauth = false,
    )
    RemoteErrorKind.AUTH_EXPIRED -> RemoteErrorSpec(
        kind = kind,
        titleRes = R.string.reader_error_auth_expired_title,
        bodyRes = R.string.reader_error_auth_expired_body,
        primaryActionRes = R.string.reader_action_sign_in_again,
        signal = AbsxSignalKind.ALARM,
        requiresReauth = true,
    )
    RemoteErrorKind.PERMISSION_DENIED -> RemoteErrorSpec(
        kind = kind,
        titleRes = R.string.reader_error_permission_denied_title,
        bodyRes = R.string.reader_error_permission_denied_body,
        primaryActionRes = R.string.reader_retry,
        signal = AbsxSignalKind.ALARM,
        requiresReauth = false,
    )
    RemoteErrorKind.CORRUPT_ARCHIVE -> RemoteErrorSpec(
        kind = kind,
        titleRes = R.string.reader_error_corrupt_archive_title,
        bodyRes = R.string.reader_error_corrupt_archive_body,
        primaryActionRes = R.string.reader_retry,
        signal = AbsxSignalKind.ALARM,
        requiresReauth = false,
    )
}

/**
 * Classifies a remote open/stream failure into one of the five actionable [RemoteErrorKind]s.
 * Walks the cause chain defensively (cycle-safe) and prefers typed exceptions over message cues.
 */
fun classifyRemoteError(throwable: Throwable): RemoteErrorKind {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = throwable
    var sawIo = false
    while (current != null && visited.add(current)) {
        if (current is IOException) sawIo = true
        classifySingleThrowable(current)?.let { return it }
        current = current.cause
    }
    return if (sawIo) RemoteErrorKind.NAS_UNREACHABLE else RemoteErrorKind.CORRUPT_ARCHIVE
}

private fun classifySingleThrowable(t: Throwable): RemoteErrorKind? = when (t) {
    is CredentialExpiredException, is TransportAuthException -> RemoteErrorKind.AUTH_EXPIRED
    is HttpStatusException -> classifyHttpStatus(t.code)
    is ZipDirectory.EocdNotFoundException, is EOFException, is ZipException -> RemoteErrorKind.CORRUPT_ARCHIVE
    is AccessDeniedException, is SecurityException -> RemoteErrorKind.PERMISSION_DENIED
    is UnknownHostException, is NoRouteToHostException, is PortUnreachableException ->
        RemoteErrorKind.OFFLINE_NETWORK
    is SocketTimeoutException, is ConnectException, is TransientExhaustedException, is TransientTransportException ->
        RemoteErrorKind.NAS_UNREACHABLE
    else -> classifyByMessage(t.message)
}

private fun classifyHttpStatus(code: Int): RemoteErrorKind? = when (code) {
    401 -> RemoteErrorKind.AUTH_EXPIRED
    403 -> RemoteErrorKind.PERMISSION_DENIED
    404, 410, 415, 422 -> RemoteErrorKind.CORRUPT_ARCHIVE
    408, 502, 503, 504 -> RemoteErrorKind.NAS_UNREACHABLE
    else -> null
}

private fun classifyByMessage(raw: String?): RemoteErrorKind? {
    val msg = raw?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
    return when {
        AUTH_MARKERS.any { it in msg } -> RemoteErrorKind.AUTH_EXPIRED
        PERMISSION_MARKERS.any { it in msg } -> RemoteErrorKind.PERMISSION_DENIED
        OFFLINE_MARKERS.any { it in msg } -> RemoteErrorKind.OFFLINE_NETWORK
        UNREACHABLE_MARKERS.any { it in msg } -> RemoteErrorKind.NAS_UNREACHABLE
        CORRUPT_MARKERS.any { it in msg } -> RemoteErrorKind.CORRUPT_ARCHIVE
        else -> null
    }
}

private val AUTH_MARKERS = listOf(
    "unauthorized",
    "logon_failure",
    "logon failure",
    "wrong_password",
    "invalid credentials",
    "auth expired",
    "reauth",
    "token expired",
    "status_password_expired",
    "401",
)

private val PERMISSION_MARKERS = listOf(
    "access_denied",
    "access denied",
    "permission denied",
    "forbidden",
    "not permitted",
    "status_access_denied",
    "403",
)

private val OFFLINE_MARKERS = listOf(
    "enetunreach",
    "network is unreachable",
    "no internet",
    "offline",
    "unknown host",
    "eai_nodata",
    "eai_noname",
    "no address associated",
)

private val UNREACHABLE_MARKERS = listOf(
    "timed out",
    "timeout",
    "econnrefused",
    "connection refused",
    "ehostunreach",
    "host unreachable",
    "nas unreachable",
    "server unreachable",
    "connection reset",
    "broken pipe",
)

private val CORRUPT_MARKERS = listOf(
    "corrupt",
    "eocd",
    "bad zip",
    "truncated",
    "invalid archive",
    "not a zip",
    "malformed",
)

private fun RemoteErrorKind.icon(): ImageVector = when (this) {
    RemoteErrorKind.OFFLINE_NETWORK -> Icons.Outlined.WifiOff
    RemoteErrorKind.NAS_UNREACHABLE -> Icons.Outlined.CloudOff
    RemoteErrorKind.AUTH_EXPIRED -> Icons.Outlined.NoAccounts
    RemoteErrorKind.PERMISSION_DENIED -> Icons.Outlined.Lock
    RemoteErrorKind.CORRUPT_ARCHIVE -> Icons.Outlined.BrokenImage
}

/**
 * Ink Editorial OLED v2 error card shown when opening a remote book fails.
 * Pairs a semantic [AbsxSignalDot] with a distinct icon shape for colour-blind accessibility,
 * and exposes one clear primary action (sign in again or retry).
 */
@Composable
internal fun RemoteReaderErrorView(
    kind: RemoteErrorKind,
    onRetry: () -> Unit,
    onReauth: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val spec = remoteErrorSpec(kind)
    val useReauth = spec.requiresReauth && onReauth != null
    Surface(
        modifier = modifier
            .padding(24.dp)
            .widthIn(max = 380.dp)
            .fillMaxWidth(),
        color = Ink.Panel,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Ink.Hairline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AbsxSignalDot(kind = spec.signal)
                Icon(
                    imageVector = kind.icon(),
                    contentDescription = null,
                    tint = Ink.Paper,
                    modifier = Modifier.size(24.dp),
                )
            }
            Text(
                text = stringResource(spec.titleRes),
                style = MaterialTheme.typography.titleMedium,
                color = Ink.Paper,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(spec.bodyRes),
                style = MaterialTheme.typography.bodySmall,
                color = Ink.PaperDim,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = if (useReauth) onReauth else onRetry,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(
                        if (useReauth) spec.primaryActionRes else R.string.reader_retry,
                    ),
                )
            }
            if (useReauth) {
                OutlinedButton(
                    onClick = onRetry,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.reader_retry))
                }
            }
        }
    }
}
