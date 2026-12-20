package com.absolutex.source.folder

import com.absolutex.model.Page
import com.absolutex.source.ComicSource
import com.absolutex.source.EntryFilter
import com.absolutex.source.NaturalOrder
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Metadata for one image file inside a remote folder book.
 *
 * @param path full remote path passed back to the read callback on [RemoteFolderComicSource.openPage].
 * @param name display/file name used for [EntryFilter.isPage] filtering and [NaturalOrder] sorting.
 * @param sizeBytes file size in bytes carried through to [Page.sizeBytes].
 */
data class RemoteFolderPage(
    val path: String,
    val name: String = path.substringAfterLast('/'),
    val sizeBytes: Long = 0L,
)

/**
 * A remote folder of loose images read as one [ComicSource].
 *
 * Filtering and ordering match [FolderComicSource]: non-image files and archiver litter are
 * dropped via [EntryFilter.isPage], and remaining pages are ordered by [NaturalOrder] over
 * [RemoteFolderPage.name] so "2.jpg" precedes "10.jpg".
 *
 * Each [openPage] call invokes [readBytes] with the full remote [RemoteFolderPage.path] and
 * wraps the returned bytes in a fresh [ByteArrayInputStream], so there is no shared descriptor
 * and concurrent reads are safe by construction.
 */
class RemoteFolderComicSource private constructor(
    override val pages: List<Page>,
    /** Parallel to [pages]: sorting reorders both together. */
    private val paths: List<String>,
    private val readBytes: (path: String) -> ByteArray,
) : ComicSource {

    override fun openPage(index: Int): InputStream {
        if (index !in pages.indices) throw IndexOutOfBoundsException("page $index of ${pages.size}")
        return ByteArrayInputStream(readBytes(paths[index]))
    }

    override fun openCover(): InputStream = openPage(0)

    /** Owns no shared handle: each read returns its own byte array. */
    override fun close() = Unit

    companion object {
        /**
         * Builds a remote folder book from [imagePaths] using [readBytes] to fetch each page.
         */
        fun open(
            imagePaths: List<String>,
            readBytes: (path: String) -> ByteArray,
        ): RemoteFolderComicSource = openEntries(
            entries = imagePaths.map { RemoteFolderPage(path = it) },
            readBytes = readBytes,
        )

        /**
         * Builds a remote folder book from [entries] (carrying optional sizes and names).
         */
        fun openEntries(
            entries: List<RemoteFolderPage>,
            readBytes: (path: String) -> ByteArray,
        ): RemoteFolderComicSource {
            val ordered = entries
                .filter { EntryFilter.isPage(it.name) }
                .sortedWith(compareBy(NaturalOrder) { it.name })
            val pages = ordered.mapIndexed { index, entry ->
                Page(index = index, entryName = entry.name, sizeBytes = entry.sizeBytes)
            }
            return RemoteFolderComicSource(
                pages = pages,
                paths = ordered.map { it.path },
                readBytes = readBytes,
            )
        }
    }
}
