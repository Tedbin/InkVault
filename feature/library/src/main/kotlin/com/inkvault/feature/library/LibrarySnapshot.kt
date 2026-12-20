package com.inkvault.feature.library

import com.inkvault.core.data.ScanSnapshot

/**
 * The sources the empty states are decided from, read together: the books, the local folders the
 * user has saved, what the scans of those folders are doing, and whether remote servers exist.
 *
 * "Has a folder" comes from the saved locations. It used to be inferred from the book list, which
 * made a folder that was added but held nothing indistinguishable from no folder at all.
 */
internal data class LibrarySnapshot(
    val books: List<LibraryBookUi>,
    val locations: Set<String>,
    val scan: ScanSnapshot,
    val hasRemoteServers: Boolean = false,
) {
    val hasLocations: Boolean get() = locations.isNotEmpty()

    /** Any scan at all: a scan of a folder about to be saved is still a scan in progress. */
    val scanning: Boolean get() = scan.scanning.isNotEmpty()

    /** Only folders still saved: a removed folder's old failure is not the user's problem. */
    val scanFailed: Boolean get() = scan.unreadable.any { it in locations }
}
