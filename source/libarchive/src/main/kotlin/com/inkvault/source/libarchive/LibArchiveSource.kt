package com.inkvault.source.libarchive

import android.os.ParcelFileDescriptor
import android.os.Trace
import com.inkvault.model.ComicInfo
import com.inkvault.model.Page
import com.inkvault.source.ComicInfoLoader
import com.inkvault.source.ComicSource
import com.inkvault.source.EntryFilter
import com.inkvault.source.NaturalOrder
import com.inkvault.source.PageReadability
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Covers .cbz/.cbr/.cb7/.cbt through one libarchive reader.
 *
 * Takes a FACTORY, not a descriptor, and opens a fresh one per read. That is a correctness
 * requirement, not a style choice:
 *
 * A descriptor cannot simply be dup()'d and handed to another thread, because the copy shares
 * its file offset and concurrent readers then corrupt each other. The native side normally
 * side-steps that by re-opening /proc/self/fd/N, which yields an independent file description
 * — but that re-check fails for a SAF descriptor, since SAF exists precisely to grant access
 * the app does not have by path. Under the reader's parallel prefetch that produced real
 * corruption on device ("Prefix found", "Bad RAR file data") rather than a clean error.
 *
 * Opening per read costs about a millisecond against a 250 ms budget and is unconditionally
 * safe, so the decode pool keeps fanning pages across the big cores (§3).
 */
class LibArchiveSource private constructor(
    private val openFd: () -> ParcelFileDescriptor,
    override val pages: List<Page>,
    /** Archive ordinal of each page, parallel to [pages]. Sorting reorders pages, not ordinals. */
    private val ordinals: IntArray,
    private val readInfo: ComicInfo?,
    override val pageReadability: PageReadability?,
    val isEncrypted: Boolean,
    private val passphrase: ArchivePassphrase,
    /** The decode-once cache of a solid archive, or null for everything read directly. */
    private val solid: SolidSession?,
) : ComicSource {

    /** A solid archive's ComicInfo arrives with the cache pass instead of delaying the open. */
    override val comicInfo: ComicInfo? get() = readInfo ?: solid?.comicInfo

    override fun openPage(index: Int): InputStream {
        val page = pages.getOrNull(index)
            ?: throw IndexOutOfBoundsException("page $index of ${pages.size}")
        fromSolid(index)?.let { return it }
        // By ordinal, never by name: two entries can share a name, and names do not survive a
        // JNI round trip byte-for-byte (see nativeList in archive_jni.c).
        val bytes = traced("absx.entryExtract") {
            passphrase.useBytes { password ->
                openFd().use { pfd -> LibArchive.nativeExtract(pfd.fd, ordinals[index], password) }
            }
        } ?: throw IOException("unreadable entry: ${page.entryName}")
        return ByteArrayInputStream(bytes)
    }

    /**
     * A contiguous run of pages in one archive walk, for the prefetch window.
     *
     * [openPage] is right for a single page — a page turn, a bookmark, a scan — and stays the
     * path for those. This is for the one caller that always wants a consecutive run, because
     * each `openPage` re-walks every entry header from zero: on the 300-page 6 MP corpus,
     * extracting a 10-page window from page 151 costs 61.2 ms as 10 calls and 45.8 ms as one
     * (tools/bench-decode.sh). The saving is paid on every window the reader opens.
     *
     * Returns a list parallel to [indexes], each element an open stream or null for the page
     * the archive could not give -- the same per-page verdict [openPage] reaches, so a torn
     * page in a 300-page book costs one page rather than the window. Callers must therefore
     * check each element rather than treating the list as all-or-nothing.
     *
     * @throws IndexOutOfBoundsException if any index is out of range, before reading anything:
     *   a partially applied window would be worse than none.
     * @throws IOException if the archive cannot be read at all.
     */
    fun openPages(indexes: List<Int>): List<InputStream?> {
        if (indexes.isEmpty()) return emptyList()
        // planWindow checks bounds BEFORE any read, and only a genuine run becomes a window.
        // A scattered set is served one page at a time, which is what it would have cost
        // anyway — routing it through the window path would save nothing and would be
        // misleading to read.
        val plan = planWindow(indexes, ordinals)
        return solidWindow(indexes) ?: directWindow(indexes, plan)
    }

    /** [openPages] from the archive itself: one window for a run, one read per page otherwise. */
    private fun directWindow(indexes: List<Int>, plan: WindowPlan): List<InputStream?> {
        val run = plan as? WindowPlan.Run
            ?: return indexes.map { openPage(it) }
        val bytes = traced("absx.entryExtract") {
            passphrase.useBytes { password ->
                openFd().use { pfd ->
                    LibArchive.nativeExtractWindow(
                        pfd.fd, run.fromOrdinal, run.count, password,
                    )
                }
            }
        } ?: throw IOException("unreadable archive")
        // Checked, not indexed: a short result would silently shift every page after the gap.
        requireWindowSize(bytes.size, indexes.size)
        return bytes.map { it?.let(::ByteArrayInputStream) }
    }

    /**
     * A page from the solid cache, waiting for the pass if it has not reached it. Null means read
     * the archive directly (no cache, or it was abandoned); an unreadable entry throws exactly as
     * the direct read does.
     */
    private fun fromSolid(index: Int): InputStream? {
        val session = solid ?: return null
        return when (val read = session.read(ordinals[index])) {
            is SolidRead.Hit -> read.stream
            SolidRead.Torn -> throw IOException("unreadable entry: ${pages[index].entryName}")
            SolidRead.Fallback -> null
        }
    }

    /** [openPages] through the cache; null if any page needs the archive, which then serves them all. */
    private fun solidWindow(indexes: List<Int>): List<InputStream?>? {
        val session = solid ?: return null
        val streams = ArrayList<InputStream?>(indexes.size)
        for (index in indexes) {
            when (val read = session.read(ordinals[index])) {
                is SolidRead.Hit -> streams += read.stream
                SolidRead.Torn -> streams += null
                SolidRead.Fallback -> {
                    streams.forEach { it?.close() }
                    return null
                }
            }
        }
        return streams
    }

    /**
     * Owns no descriptor; clear the session password and reject subsequent reads. A solid cache
     * pass is told to stop (it ends within one entry and releases its own descriptor).
     */
    override fun close() {
        solid?.close()
        passphrase.close()
    }

    companion object {
        private const val MAX_COMIC_INFO_BYTES = 1024 * 1024

        private inline fun <T> traced(name: String, block: () -> T): T {
            Trace.beginSection(name)
            return try {
                block()
            } finally {
                Trace.endSection()
            }
        }

        /**
         * @param openFd must return a NEW, independent descriptor on every call.
         * @throws IOException if the container cannot be read at all. A container that reads
         * partially retains discovered slots and reports readable payloads separately.
         */
        fun open(openFd: () -> ParcelFileDescriptor): LibArchiveSource = open(null, openFd)

        /**
         * Copies [passphrase]; the caller owns and should clear its CharArray after this call.
         * Only a successful encrypted source retains its copy, until [close]. UTF-8 passwords
         * must be nonempty and contain no NUL (libarchive's C-string contract).
         * The reader catches [ArchivePasswordException] at its open boundary (ReaderViewModel):
         * required/rejected passwords prompt and retry, unsupported encryption is terminal.
         */
        fun open(passphrase: CharArray?, openFd: () -> ParcelFileDescriptor): LibArchiveSource =
            open(passphrase, null, openFd)

        /**
         * [open] for a reader that wants a solid 7z decoded ONCE: with [cache] set, a solid archive
         * is written page by page to the cache directory by one background pass, and every later
         * read waits for or reads that copy instead of re-decoding the block. Anything else (no
         * cache, a non-solid archive, a book too large for the cap, a full disk) reads directly,
         * exactly as before. Pass null from anything that opens books in bulk (covers, scans).
         */
        fun open(
            passphrase: CharArray?,
            cache: SolidCacheConfig?,
            openFd: () -> ParcelFileDescriptor,
        ): LibArchiveSource =
            traced("absx.archiveOpen") {
                val owned = ArchivePassphrase(passphrase)
                var transferred = false
                try {
                    owned.useBytes { password -> openWithPassword(openFd, owned, password, cache) }
                        .also { transferred = true }
                } finally {
                    if (!transferred) owned.close()
                }
            }

        /**
         * The container's ComicInfo.xml, or null. **Never throws.**
         *
         * That is the guarantee #38 exists to deliver, and it is load-bearing: this runs
         * unconditionally on every open, so a corrupt or truncated sidecar — or a wrong password
         * against an encrypted one — must cost the metadata and nothing else. The branch this
         * was rebuilt from wrapped the failure in another IOException and rethrew it, which
         * turns a bad sidecar into a book that will not open at all.
         *
         * The cap is checked after extraction because the limit would otherwise have to live in
         * JNI, and it is [MAX_COMIC_INFO_BYTES] rather than a literal so it is stated once.
         */
        private fun comicInfoFrom(
            openFd: () -> ParcelFileDescriptor,
            raw: Array<ByteArray>,
            password: ByteArray?,
        ): ComicInfo? = runCatching {
            ComicInfoLoader.from(raw.map { String(it, Charsets.UTF_8) }) { ordinal ->
                val bytes = openFd().use { pfd -> LibArchive.nativeExtract(pfd.fd, ordinal, password) }
                bytes?.takeIf { it.size <= MAX_COMIC_INFO_BYTES }?.let { ordinal to it }
            }
        }.getOrNull()

        private fun openWithPassword(
            openFd: () -> ParcelFileDescriptor,
            owned: ArchivePassphrase,
            password: ByteArray?,
            cache: SolidCacheConfig?,
        ): LibArchiveSource {
            // Out-params rather than a richer return type: the listing already crosses JNI, and
            // whether it reached clean EOF — and whether anything in it is encrypted — are the
            // two bits separating "this is the whole book" from "this is what survived".
            val complete = BooleanArray(1)
            val encrypted = BooleanArray(1)
            val raw = traced("absx.entryList") {
                openFd().use { LibArchive.nativeList(it.fd, complete, encrypted, password) }
            }
                ?: throw IOException("not a readable archive")
            // String(bytes, UTF_8) substitutes U+FFFD for malformed input instead of throwing, so
            // a Shift-JIS name from an old Japanese scan degrades to mojibake, not to a crash.
            // TODO(phase6): charset detection for legacy non-UTF-8 names.
            val kept = raw
                .mapIndexed { ordinal, bytes -> ordinal to String(bytes, Charsets.UTF_8) }
                .filter { (_, name) -> EntryFilter.isPage(name) }
                // Stable sort: entries with identical names keep their archive order.
                .sortedWith(compareBy(NaturalOrder) { it.second })
            val pages = kept.mapIndexed { i, (_, name) -> Page(index = i, entryName = name) }
            val ordinals = IntArray(kept.size) { kept[it].first }
            // Locate against the RAW entry list (ordinals must match nativeExtract), parse once;
            // a missing, unreadable or malformed ComicInfo costs the metadata, not the open.
            // A solid archive's cache starts here instead, and delivers ComicInfo with the pass:
            // 7-Zip writes it LAST in the block, so reading it now would decode the whole block
            // before page one.
            val solid = if (cache != null && complete[0] && !encrypted[0]) {
                startNativeSolidCache(cache, NativeSolidArchive(openFd, owned), raw, ordinals)
            } else {
                null
            }
            val info = if (solid != null) null else comicInfoFrom(openFd, raw, password)
            // Only recovery pays for payload validation. A single password probe verifies the
            // session passphrase before any page is read; readability is counted in a single
            // pass over the discovered ordinals.
            val recovery = !complete[0] || (info?.pageCount ?: 0) > pages.size
            val readability = computeReadability(openFd, ordinals, info, recovery, encrypted[0], password)
            // A plain archive keeps no copy of the password it never needed.
            if (!encrypted[0]) owned.forget()
            return LibArchiveSource(openFd, pages, ordinals, info, readability, encrypted[0], owned, solid)
        }

        /**
         * The recovery report, or null — and null on every ordinary open, encrypted or not.
         *
         * [ComicSource.pageReadability] is recovery-only by contract ("null means unverified, NOT
         * that every page is readable"), and [PageReadability.inspect] decompresses every page,
         * which is why it is "only used on recovery". Encryption is not recovery. Routing every
         * encrypted open through the count reported a damage notice on healthy books and read the
         * whole archive before page one; a torn page in an encrypted archive now behaves exactly
         * as one in a plain archive already did — unreported until reached, then degraded.
         *
         * The password probe still runs for every encrypted open, recovery or not: a wrong
         * passphrase must fail closed here rather than on some later page. One descriptor serves
         * both the probe and the count, so a recovery open is still a single archive scan.
         */
        private fun computeReadability(
            openFd: () -> ParcelFileDescriptor,
            ordinals: IntArray,
            info: ComicInfo?,
            recovery: Boolean,
            encrypted: Boolean,
            password: ByteArray?,
        ): PageReadability? {
            if (!recovery && !encrypted) return null
            return openFd().use { probeFd ->
                if (encrypted) probePassword(probeFd, ordinals, password)
                if (!recovery) return@use null
                PageReadability.inspect(ordinals.toList(), info?.pageCount) { ordinal ->
                    LibArchive.nativeExtract(probeFd.fd, ordinal, password)?.isNotEmpty() == true
                }
            }
        }

        /**
         * Fails closed on a wrong or missing passphrase before any page is read, rather than
         * mid-session on some later page. Called for that effect alone: the native side throws
         * WrongPasswordException / PasswordRequiredException for a password diagnostic, so a
         * *null* return means the entry could not be read with a password that is fine — a torn
         * CRC or a truncated entry. That must not refuse the book (§2 degrades), so it is ignored
         * here and the page fails when it is reached. The passphrase is passed through uncopied:
         * copy_passphrase in the JNI takes its own copy and wipes it on every exit, so a second
         * Kotlin-side copy would only be one more plaintext array to forget to clear.
         */
        private fun probePassword(probeFd: ParcelFileDescriptor, ordinals: IntArray, password: ByteArray?) {
            val firstOrdinal = ordinals.getOrNull(0) ?: return
            LibArchive.nativeExtract(probeFd.fd, firstOrdinal, password)
        }
    }
}
