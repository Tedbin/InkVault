package com.absolutex.source.libarchive

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream

/**
 * Header checkpoint record for one regular-file ordinal inside an archive (RAR/TAR/7z/ZIP).
 *
 * [headerOffset] is the byte offset reported by `archive_read_header_position`, [packSize] is the
 * declared entry size (or `-1L` when unset by the container), and [isSolid] flags entries belonging
 * to a solid compression block where random header-seeking cannot skip prior decode state.
 */
data class ArchiveOffsetEntry(
    val ordinal: Int,
    val headerOffset: Long,
    val packSize: Long,
    val isSolid: Boolean = false,
)

/**
 * Persistent `(ordinal -> headerOffset, packSize, isSolid)` offset checkpoint index for inline-
 * header archives (CBR/CBT) and secondary fast-open metadata.
 *
 * Validated on load against the source archive's [fileSize] and [mtimeMs], plus a magic header,
 * format version, entry-count bound, and trailing CRC32 checksum so truncated or stale cache files
 * are discarded cleanly instead of yielding bogus offsets.
 */
class ArchiveOffsetIndex(
    val fileSize: Long,
    val mtimeMs: Long,
    entries: List<ArchiveOffsetEntry>,
) {
    val entries: List<ArchiveOffsetEntry> = entries.toList()
    private val byOrdinal: Map<Int, ArchiveOffsetEntry> =
        this.entries.associateBy { it.ordinal }

    val size: Int get() = entries.size

    operator fun get(ordinal: Int): ArchiveOffsetEntry? = byOrdinal[ordinal]

    fun entryFor(ordinal: Int): ArchiveOffsetEntry? = byOrdinal[ordinal]

    fun isValidFor(fileSize: Long, mtimeMs: Long): Boolean =
        this.fileSize == fileSize && this.mtimeMs == mtimeMs

    /**
     * Atomically writes this index to [target] via a sibling temp file + move so a crash or LMK
     * kill never leaves a half-written index file.
     */
    @Throws(IOException::class)
    fun writeTo(target: File) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent, ".${target.name}.${System.nanoTime()}.tmp")
        var succeeded = false
        try {
            FileOutputStream(tmp).use { fos ->
                writeTo(fos)
                fos.fd.sync()
            }
            moveAtomically(tmp, target)
            succeeded = true
        } finally {
            if (!succeeded) tmp.delete()
        }
    }

    @Throws(IOException::class)
    internal fun writeTo(rawOut: java.io.OutputStream) {
        require(entries.size <= MAX_ENTRIES) {
            "too many offset entries: ${entries.size} > $MAX_ENTRIES"
        }
        val crc = CRC32()
        val checked = CheckedOutputStream(BufferedOutputStream(rawOut), crc)
        val out = DataOutputStream(checked)
        out.writeInt(MAGIC)
        out.writeShort(VERSION.toInt())
        out.writeShort(0) // reserved flags
        out.writeLong(fileSize)
        out.writeLong(mtimeMs)
        out.writeInt(entries.size)
        for (entry in entries) {
            out.writeInt(entry.ordinal)
            out.writeLong(entry.headerOffset)
            out.writeLong(entry.packSize)
            out.writeByte(if (entry.isSolid) FLAG_SOLID else 0)
        }
        out.flush()
        // Trailer CRC is outside CheckedOutputStream so the checksum covers every prior byte.
        val trailer = DataOutputStream(rawOut)
        trailer.writeInt(crc.value.toInt())
        trailer.flush()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArchiveOffsetIndex) return false
        return fileSize == other.fileSize && mtimeMs == other.mtimeMs && entries == other.entries
    }

    override fun hashCode(): Int {
        var result = fileSize.hashCode()
        result = 31 * result + mtimeMs.hashCode()
        result = 31 * result + entries.hashCode()
        return result
    }

    companion object {
        private const val MAGIC: Int = 0x41425849 // "ABXI"
        private const val VERSION: Short = 1
        private const val FLAG_SOLID: Int = 1
        const val MAX_ENTRIES: Int = 20_000

        /**
         * Reads and validates an index from [file]. Returns null when the file does not exist, is
         * corrupt/truncated, fails CRC32, or does not match [expectedFileSize]/[expectedMtimeMs].
         */
        fun readFrom(
            file: File,
            expectedFileSize: Long,
            expectedMtimeMs: Long,
        ): ArchiveOffsetIndex? {
            if (!file.isFile) return null
            val loaded = runCatching {
                FileInputStream(file).use { fis -> readFrom(fis) }
            }.getOrNull() ?: return null
            return loaded.takeIf { it.isValidFor(expectedFileSize, expectedMtimeMs) }
        }

        internal fun readFrom(rawIn: java.io.InputStream): ArchiveOffsetIndex? {
            val buffered = BufferedInputStream(rawIn)
            val crc = CRC32()
            // Read payload bytes through a single stream so CRC verification matches writeTo().
            val data = DataInputStream(buffered)
            val headerBytes = ByteArray(HEADER_BYTES)
            if (readFullyOrFalse(data, headerBytes).not()) return null
            crc.update(headerBytes)

            val hIn = DataInputStream(headerBytes.inputStream())
            if (hIn.readInt() != MAGIC) return null
            if (hIn.readShort() != VERSION) return null
            hIn.readShort() // reserved
            val fileSize = hIn.readLong()
            val mtimeMs = hIn.readLong()
            val count = hIn.readInt()
            if (count < 0 || count > MAX_ENTRIES) return null

            val entryBuf = ByteArray(ENTRY_BYTES)
            val entries = ArrayList<ArchiveOffsetEntry>(count)
            for (i in 0 until count) {
                if (!readFullyOrFalse(data, entryBuf)) return null
                crc.update(entryBuf)
                val eIn = DataInputStream(entryBuf.inputStream())
                val ordinal = eIn.readInt()
                val headerOffset = eIn.readLong()
                val packSize = eIn.readLong()
                val flags = eIn.readUnsignedByte()
                if (ordinal < 0 || headerOffset < 0L) return null
                entries += ArchiveOffsetEntry(
                    ordinal = ordinal,
                    headerOffset = headerOffset,
                    packSize = packSize,
                    isSolid = (flags and FLAG_SOLID) != 0,
                )
            }
            val expectedCrc = runCatching { data.readInt() }.getOrNull() ?: return null
            if (expectedCrc != crc.value.toInt()) return null
            return ArchiveOffsetIndex(fileSize, mtimeMs, entries)
        }

        private const val HEADER_BYTES = 4 + 2 + 2 + 8 + 8 + 4
        private const val ENTRY_BYTES = 4 + 8 + 8 + 1

        private fun readFullyOrFalse(input: DataInputStream, dst: ByteArray): Boolean = try {
            input.readFully(dst)
            true
        } catch (_: IOException) {
            false
        }

        private fun moveAtomically(src: File, dst: File) {
            try {
                Files.move(
                    src.toPath(),
                    dst.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
