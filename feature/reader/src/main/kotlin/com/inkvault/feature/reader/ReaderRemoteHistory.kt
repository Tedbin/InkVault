package com.inkvault.feature.reader

import android.net.Uri
import com.inkvault.core.data.OpenedBooks
import com.inkvault.core.data.runCatchingCancellable
import com.inkvault.core.decode.PageImage
import com.inkvault.remote.core.parseRemoteUri
import java.util.concurrent.ConcurrentHashMap

internal fun needsEviction(pages: ConcurrentHashMap<Int, PageImage>, maxResidentBytes: Long): Boolean =
    pages.size > ReaderViewModel.MAX_RESIDENT_PAGES ||
        pages.values.sumOf { it.estimatedResidentBytes } > maxResidentBytes

internal suspend fun OpenedBooks.recordRemoteHistory(
    uri: Uri,
    remoteDisplayName: String?,
    remoteSizeBytes: Long?,
    bookId: String,
    count: Int,
) {
    runCatchingCancellable {
        val location = parseRemoteUri(uri.toString())
        recordRemote(
            remoteUri = uri.toString(),
            serverId = location.serverId,
            remotePath = location.path,
            fileName = remoteDisplayName ?: location.displayName,
            sizeBytes = remoteSizeBytes ?: 0L,
            contentKey = bookId,
            pageCount = count.takeIf { it > 0 },
        )
    }
}
