package com.inkvault.feature.reader

import android.graphics.Bitmap
import android.os.Trace
import android.util.Log
import com.inkvault.core.decode.PageImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

private const val RECOVERY_TAG = "ReaderViewModel"

internal const val TRANSIENT_PAGE_RETRY_MS = 150L

private val NETWORK_ERROR_TOKENS = listOf(
    "timeout",
    "timed out",
    "connection",
    "reset",
    "broken pipe",
    "unreachable",
    "smb",
    "network",
)

/** Classifies per-page read failures so the UI can show actionable hints (#57). */
enum class PageReadError {
    NETWORK_TIMEOUT,
    DECODE_ERROR,
}

internal fun recordPageFailure(
    index: Int,
    cause: Throwable,
    isRemote: Boolean,
    failedPages: MutableStateFlow<Set<Int>>,
    failedReasons: MutableStateFlow<Map<Int, PageReadError>>,
): PageImage? {
    Log.e(RECOVERY_TAG, "page $index unreadable", cause)
    failedReasons.value += index to classifyPageReadError(cause, isRemote)
    failedPages.value += index
    return null
}

/** Classifies a per-page read/decode failure into network timeout vs. decode error (#57). */
internal fun classifyPageReadError(cause: Throwable, isRemote: Boolean): PageReadError {
    var result = PageReadError.DECODE_ERROR
    var cursor: Throwable? = cause
    while (cursor != null && result == PageReadError.DECODE_ERROR) {
        val msg = cursor.message?.lowercase().orEmpty()
        val isTimeoutException = cursor is SocketTimeoutException || cursor is InterruptedIOException
        val isRemoteNetworkMsg = isRemote && NETWORK_ERROR_TOKENS.any { it in msg }
        if (isTimeoutException || isRemoteNetworkMsg) {
            result = PageReadError.NETWORK_TIMEOUT
        }
        cursor = cursor.cause
    }
    return result
}

@Suppress("TooGenericExceptionCaught", "LongParameterList")
internal suspend fun decodeBaseWithRetry(
    index: Int,
    image: PageImage,
    width: Int,
    height: Int,
    retryOnFailure: Boolean,
    stillOpen: () -> Boolean,
    onFailed: (Throwable) -> Unit,
): Bitmap? {
    val maxAttempts = if (retryOnFailure) 2 else 1
    var lastError: Throwable? = null
    for (attempt in 1..maxAttempts) {
        Trace.beginSection("absx.base p=$index ${width}x$height")
        try {
            val bmp = image.decodeBase(width, height)
            if (bmp != null) return bmp
            lastError = IOException("base layer returned null for page $index")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            lastError = t
        } finally {
            Trace.endSection()
        }
        if (attempt < maxAttempts && stillOpen()) {
            delay(TRANSIENT_PAGE_RETRY_MS)
        }
    }
    if (stillOpen()) {
        onFailed(lastError ?: IOException("base layer decode failed for page $index"))
    }
    return null
}
