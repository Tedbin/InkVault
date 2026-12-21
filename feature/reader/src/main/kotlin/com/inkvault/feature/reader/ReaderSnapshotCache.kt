package com.inkvault.feature.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt

/** A cached disk snapshot decoded for immediate reopen display (#62). */
data class LoadedSnapshot(
    val bookId: String,
    val pageIndex: Int,
    val bitmap: Bitmap,
)

/**
 * Bounded LRU disk cache of lightweight screen-width JPEG page snapshots under
 * `context.cacheDir/reader_snapshots/` (#62).
 *
 * Eliminates multi-second black screens when reopening huge remote SMB PDFs while keeping
 * storage strictly bounded (LRU eviction) and automatically cleared by Android's Clear Cache.
 */
internal class ReaderSnapshotCache(
    cacheDir: File,
    private val maxBytes: Long = MAX_BYTES,
) {
    private val dir = File(cacheDir, DIR_NAME)
    private val lock = Any()

    /**
     * Downscales [bitmap] to screen width (if larger), compresses as JPEG, and writes atomically
     * to disk under [bookId] + [pageIndex], updating the fast URI pointer when [uri] is present.
     */
    fun save(bookId: String, pageIndex: Int, uri: String?, bitmap: Bitmap) {
        if (bookId.isBlank() || pageIndex < 0 || bitmap.isRecycled) return
        val jpegBytes = encodeSnapshotJpeg(bitmap) ?: return
        saveBytes(bookId, pageIndex, uri, jpegBytes)
    }

    /** Writes pre-encoded [jpegBytes] atomically to disk and enforces the LRU disk ceiling. */
    internal fun saveBytes(bookId: String, pageIndex: Int, uri: String?, jpegBytes: ByteArray) {
        if (bookId.isBlank() || pageIndex < 0 || jpegBytes.isEmpty()) return
        synchronized(lock) {
            if (!dir.exists() && !dir.mkdirs()) return
            val snapFile = snapshotFile(bookId, pageIndex)
            writeAtomic(snapFile, jpegBytes)
            if (!uri.isNullOrBlank()) {
                val metaFile = uriMetaFile(uri)
                writeAtomic(metaFile, "$bookId\n$pageIndex".toByteArray(Charsets.UTF_8))
            }
            evictIfNeededLocked()
        }
    }

    /** Loads the cached snapshot bitmap for ([bookId], [pageIndex]), or null on miss. */
    fun load(bookId: String, pageIndex: Int): Bitmap? {
        if (bookId.isBlank() || pageIndex < 0) return null
        val file = synchronized(lock) {
            val candidate = snapshotFile(bookId, pageIndex)
            if (!candidate.isFile) return null
            candidate.setLastModified(System.currentTimeMillis())
            candidate
        }
        return decodeSnapshotFile(file)
    }

    /**
     * Resolves the last-read snapshot for [uri] without waiting on remote SMB/SAF open or Room,
     * returning null if no snapshot exists yet.
     */
    fun loadForUri(uri: String): LoadedSnapshot? {
        if (uri.isBlank()) return null
        val ref = readUriPointer(uri) ?: return null
        val bmp = load(ref.first, ref.second) ?: return null
        return LoadedSnapshot(bookId = ref.first, pageIndex = ref.second, bitmap = bmp)
    }

    /** Reads the raw cached bytes for ([bookId], [pageIndex]) without Bitmap decoding (for tests). */
    internal fun readBytes(bookId: String, pageIndex: Int): ByteArray? = synchronized(lock) {
        val file = snapshotFile(bookId, pageIndex)
        if (!file.isFile) return null
        file.setLastModified(System.currentTimeMillis())
        runCatching { file.readBytes() }.getOrNull()
    }

    /** Resolves the `(bookId, pageIndex)` pointer saved for [uri], or null on miss. */
    internal fun readUriPointer(uri: String): Pair<String, Int>? = synchronized(lock) {
        val meta = uriMetaFile(uri)
        if (!meta.isFile) return null
        meta.setLastModified(System.currentTimeMillis())
        val lines = runCatching { meta.readLines(Charsets.UTF_8) }.getOrNull() ?: return null
        if (lines.size < 2) return null
        val id = lines[0]
        val page = lines[1].toIntOrNull() ?: return null
        if (id.isBlank() || page < 0) null else id to page
    }

    /** Current total bytes occupied by snapshot files on disk. */
    internal fun totalBytes(): Long = synchronized(lock) {
        dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    private fun evictIfNeededLocked() {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(TMP_SUFFIX) } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        val ordered = files.sortedBy { it.lastModified() }
        for (file in ordered) {
            if (total <= maxBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val tmp = File(dir, "${target.name}$TMP_SUFFIX")
        runCatching {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }.onFailure {
            runCatching { tmp.delete() }
        }
    }

    private fun snapshotFile(bookId: String, pageIndex: Int): File =
        File(dir, "snap_${sha256Prefix("$bookId\u0000$pageIndex")}$JPG_SUFFIX")

    private fun uriMetaFile(uri: String): File =
        File(dir, "uri_${sha256Prefix(uri)}$META_SUFFIX")

    companion object {
        internal const val DIR_NAME = "reader_snapshots"
        internal const val MAX_BYTES = 24L * 1024L * 1024L
        internal const val MAX_EDGE_PX = 1440
        internal const val JPEG_QUALITY = 80
        private const val HASH_HEX_LEN = 24
        private const val JPG_SUFFIX = ".jpg"
        private const val META_SUFFIX = ".meta"
        private const val TMP_SUFFIX = ".tmp"
        private const val INITIAL_BUFFER_BYTES = 64 * 1024

        private fun decodeSnapshotFile(file: File): Bitmap? = runCatching {
            BitmapFactory.decodeFile(
                file.path,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
            )
        }.getOrNull()

        private fun encodeSnapshotJpeg(bitmap: Bitmap): ByteArray? {
            var software: Bitmap? = null
            var scaled: Bitmap? = null
            return try {
                runCatching {
                    val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
                        bitmap.copy(Bitmap.Config.ARGB_8888, false)?.also { software = it }
                            ?: return@runCatching null
                    } else {
                        bitmap
                    }
                    val longest = max(readable.width, readable.height)
                    val toEncode = if (longest > MAX_EDGE_PX) {
                        val ratio = MAX_EDGE_PX.toFloat() / longest.toFloat()
                        val dstW = (readable.width * ratio).roundToInt().coerceAtLeast(1)
                        val dstH = (readable.height * ratio).roundToInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(readable, dstW, dstH, true).also {
                            if (it !== readable) scaled = it
                        }
                    } else {
                        readable
                    }
                    val out = ByteArrayOutputStream(INITIAL_BUFFER_BYTES)
                    if (!toEncode.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                        return@runCatching null
                    }
                    out.toByteArray()
                }.getOrNull()
            } finally {
                scaled?.recycle()
                software?.recycle()
            }
        }

        private fun sha256Prefix(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(HASH_HEX_LEN)
            for (b in digest) {
                if (sb.length >= HASH_HEX_LEN) break
                sb.append(String.format(java.util.Locale.US, "%02x", b))
            }
            return sb.toString()
        }
    }
}
