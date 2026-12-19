package com.absolutex.remote.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.PipeShare
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.EnumSet

/**
 * Enumerates accessible SMB disk shares via DCERPC `NetrShareEnum` (Level 1) over `IPC$\srvsvc`,
 * and supports share-less authentication probing when the user omits the share name.
 */
object SmbShareEnumerator {

    private const val IPC_SHARE = "IPC$"
    private const val SRVSVC_PIPE = "srvsvc"
    private const val DCERPC_HEADER_LEN = 24
    private const val PTYPE_REQUEST: Byte = 0
    private const val PTYPE_RESPONSE: Byte = 2
    private const val PTYPE_BIND: Byte = 11
    private const val PTYPE_BIND_ACK: Byte = 12
    private const val PFC_FIRST_FRAG: Int = 0x01
    private const val PFC_LAST_FRAG: Int = 0x02
    private const val OPNUM_NETR_SHARE_ENUM: Short = 15
    private const val STYPE_DISKTREE = 0
    private const val STYPE_TYPE_MASK = 0x0FFFFFFF
    private const val STYPE_SPECIAL = 0x80000000.toInt()
    private const val MAX_FRAG_BYTES = 4280
    private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024

    /**
     * Connects to [host]:[port], authenticates with [username]/[password], and binds `IPC$`
     * to verify credentials without requiring a specific disk share name.
     */
    @Suppress("TooGenericExceptionCaught")
    fun connectAuthOnly(
        host: String,
        port: Int,
        username: String,
        password: CharArray,
        allowUnsigned: Boolean,
    ): SmbConnection {
        val config = SmbConfigFactory.build(allowUnsigned)
        val client = SMBClient(config)
        try {
            val connection = client.connect(host, port)
            val session = connection.authenticate(
                AuthenticationContext(username, password, null),
            )
            val ipc = session.connectShare(IPC_SHARE)
            return AuthOnlyConnection(ipc, client)
        } catch (e: IOException) {
            runCatching { client.close() }
            throw e
        } catch (e: RuntimeException) {
            runCatching { client.close() }
            throw IOException("smb connect failed", e)
        }
    }

    /**
     * Connects to `IPC$\srvsvc` and invokes `NetrShareEnum` (Level 1) to list visible disk shares.
     */
    @Suppress("TooGenericExceptionCaught")
    fun listShares(
        host: String,
        port: Int,
        username: String,
        password: CharArray,
        allowUnsigned: Boolean,
    ): List<SmbEntry> {
        val config = SmbConfigFactory.build(allowUnsigned)
        val client = SMBClient(config)
        try {
            val connection = client.connect(host, port)
            val session = connection.authenticate(
                AuthenticationContext(username, password, null),
            )
            val ipc = session.connectShare(IPC_SHARE) as? PipeShare
                ?: throw IOException("IPC$ is not a pipe share")
            ipc.use { pipeShare ->
                val pipe = pipeShare.open(
                    SRVSVC_PIPE,
                    SMB2ImpersonationLevel.Impersonation,
                    EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
                pipe.use { namedPipe ->
                    val bindResp = namedPipe.transact(buildBindPdu())
                    verifyBindAck(bindResp)

                    val reqPdu = buildNetrShareEnumPdu(host)
                    val firstFrag = namedPipe.transact(reqPdu)
                    val stubOut = ByteArrayOutputStream()
                    var lastFrag = appendResponseFragment(firstFrag, stubOut)
                    val readBuf = ByteArray(MAX_FRAG_BYTES * 2)
                    while (!lastFrag) {
                        val n = namedPipe.read(readBuf)
                        if (n <= 0) throw IOException("truncated DCERPC response")
                        val frag = readBuf.copyOf(n)
                        lastFrag = appendResponseFragment(frag, stubOut)
                        if (stubOut.size() > MAX_RESPONSE_BYTES) {
                            throw IOException("DCERPC share list exceeds limit")
                        }
                    }
                    return parseNetrShareEnumResponse(stubOut.toByteArray())
                }
            }
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw IOException("smb share enumeration failed", e)
        } finally {
            runCatching { client.close() }
        }
    }

    internal fun buildBindPdu(): ByteArray {
        val buf = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(5) // rpc_vers
        buf.put(0) // rpc_vers_minor
        buf.put(PTYPE_BIND)
        buf.put((PFC_FIRST_FRAG or PFC_LAST_FRAG).toByte())
        buf.put(byteArrayOf(0x10, 0x00, 0x00, 0x00)) // NDR little-endian
        buf.putShort(72) // frag_length
        buf.putShort(0) // auth_length
        buf.putInt(1) // call_id
        buf.putShort(MAX_FRAG_BYTES.toShort()) // max_xmit_frag
        buf.putShort(MAX_FRAG_BYTES.toShort()) // max_recv_frag
        buf.putInt(0) // assoc_group_id
        buf.put(1) // p_context_elem.n_context_elem
        buf.put(byteArrayOf(0, 0, 0)) // reserved
        // Context item 0
        buf.putShort(0) // p_cont_id
        buf.put(1) // n_transfer_syn
        buf.put(0) // reserved
        // Abstract syntax: SRVSVC 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0
        buf.put(
            byteArrayOf(
                0xc8.toByte(), 0x4f, 0x32, 0x4b,
                0x70, 0x16,
                0xd3.toByte(), 0x01,
                0x12, 0x78, 0x5a, 0x47, 0xbf.toByte(), 0x6e, 0xe1.toByte(), 0x88.toByte(),
            ),
        )
        buf.putShort(3) // if_vers_major
        buf.putShort(0) // if_vers_minor
        // Transfer syntax: NDR32 8a885d04-1ceb-11c9-9fe8-08002b104860 v2.0
        buf.put(
            byteArrayOf(
                0x04, 0x5d, 0x88.toByte(), 0x8a.toByte(),
                0xeb.toByte(), 0x1c,
                0xc9.toByte(), 0x11,
                0x9f.toByte(), 0xe8.toByte(), 0x08, 0x00, 0x2b, 0x10, 0x48, 0x60,
            ),
        )
        buf.putShort(2) // vers_major
        buf.putShort(0) // vers_minor
        return buf.array()
    }

    internal fun verifyBindAck(response: ByteArray) {
        if (response.size < 16 || response[2] != PTYPE_BIND_ACK) {
            throw IOException("SRVSVC DCERPC bind failed (ptype=${response.getOrNull(2)})")
        }
    }

    internal fun buildNetrShareEnumPdu(host: String): ByteArray {
        val serverUnc = "\\\\$host\u0000"
        val utf16 = serverUnc.toByteArray(StandardCharsets.UTF_16LE)
        val charCount = serverUnc.length
        val pad = (4 - (utf16.size % 4)) % 4

        val stubLen = 4 + // ServerName referent id
            12 + utf16.size + pad + // MaxCount, Offset, ActualCount, chars, pad
            4 + // InfoStruct.Level = 1
            4 + // InfoStruct.ShareInfo union switch = 1
            4 + // ShareInfo1Container referent id
            4 + // EntriesRead = 0
            4 + // Buffer = NULL
            4 + // PreferedMaximumLength = 0xFFFFFFFF
            4 + // ResumeHandle referent id
            4 // ResumeHandle = 0

        val totalLen = DCERPC_HEADER_LEN + stubLen
        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        // DCERPC Request header
        buf.put(5)
        buf.put(0)
        buf.put(PTYPE_REQUEST)
        buf.put((PFC_FIRST_FRAG or PFC_LAST_FRAG).toByte())
        buf.put(byteArrayOf(0x10, 0x00, 0x00, 0x00))
        buf.putShort(totalLen.toShort())
        buf.putShort(0) // auth_length
        buf.putInt(2) // call_id
        buf.putInt(stubLen) // alloc_hint
        buf.putShort(0) // p_cont_id
        buf.putShort(OPNUM_NETR_SHARE_ENUM)
        // Stub: ServerName
        buf.putInt(0x00020000)
        buf.putInt(charCount)
        buf.putInt(0)
        buf.putInt(charCount)
        buf.put(utf16)
        repeat(pad) { buf.put(0) }
        // Stub: InfoStruct (Level 1)
        buf.putInt(1)
        buf.putInt(1)
        buf.putInt(0x00020004)
        buf.putInt(0)
        buf.putInt(0)
        // Stub: PreferedMaximumLength + ResumeHandle
        buf.putInt(-1)
        buf.putInt(0x00020008)
        buf.putInt(0)
        return buf.array()
    }

    internal fun appendResponseFragment(fragment: ByteArray, out: ByteArrayOutputStream): Boolean {
        if (fragment.size < DCERPC_HEADER_LEN) {
            throw IOException("short DCERPC fragment: ${fragment.size}")
        }
        val ptype = fragment[2]
        if (ptype != PTYPE_RESPONSE) {
            throw IOException("unexpected DCERPC ptype: $ptype")
        }
        val flags = fragment[3].toInt() and 0xFF
        val hdr = ByteBuffer.wrap(fragment, 8, 4).order(ByteOrder.LITTLE_ENDIAN)
        val fragLen = hdr.short.toInt() and 0xFFFF
        val authLen = hdr.short.toInt() and 0xFFFF
        val effectiveEnd = minOf(fragLen, fragment.size) - authLen
        if (effectiveEnd > DCERPC_HEADER_LEN) {
            out.write(fragment, DCERPC_HEADER_LEN, effectiveEnd - DCERPC_HEADER_LEN)
        }
        return (flags and PFC_LAST_FRAG) != 0
    }

    internal fun parseNetrShareEnumResponse(stub: ByteArray): List<SmbEntry> {
        val buf = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.remaining() < 20) return emptyList()
        val level = buf.int
        val unionSwitch = buf.int
        if (level != 1 || unionSwitch != 1) {
            throw IOException("unexpected NetrShareEnum level=$level switch=$unionSwitch")
        }
        val containerRef = buf.int
        if (containerRef == 0) return emptyList()
        val entriesRead = buf.int
        val bufferRef = buf.int
        if (entriesRead <= 0 || bufferRef == 0) return emptyList()

        if (buf.remaining() < 4) return emptyList()
        val maxCount = buf.int
        val count = minOf(entriesRead, maxCount)
        if (count <= 0) return emptyList()

        data class RawEntry(val nameRef: Int, val type: Int, val remarkRef: Int)
        val rawEntries = ArrayList<RawEntry>(count)
        repeat(count) {
            if (buf.remaining() < 12) throw IOException("truncated SHARE_INFO_1 array")
            rawEntries.add(RawEntry(nameRef = buf.int, type = buf.int, remarkRef = buf.int))
        }

        val shares = ArrayList<SmbEntry>(count)
        for (entry in rawEntries) {
            val name = if (entry.nameRef != 0) readNdrUnicodeString(buf) else ""
            if (entry.remarkRef != 0) readNdrUnicodeString(buf)
            val isDisk = (entry.type and STYPE_TYPE_MASK) == STYPE_DISKTREE
            val isSpecial = (entry.type and STYPE_SPECIAL) != 0
            if (isDisk && !isSpecial && !name.endsWith("$") && isListableName(name)) {
                shares.add(SmbEntry(name = name, isDirectory = true, sizeBytes = 0L))
            }
        }
        return shares
    }

    private fun readNdrUnicodeString(buf: ByteBuffer): String {
        align4(buf)
        if (buf.remaining() < 12) throw IOException("truncated NDR string header")
        buf.int // maxCount
        buf.int // offset
        val actualCount = buf.int
        if (actualCount < 0) throw IOException("negative NDR string length")
        val byteLen = actualCount * 2
        if (buf.remaining() < byteLen) throw IOException("truncated NDR string body")
        val bytes = ByteArray(byteLen)
        buf.get(bytes)
        align4(buf)
        return String(bytes, StandardCharsets.UTF_16LE).trimEnd('\u0000')
    }

    private fun align4(buf: ByteBuffer) {
        val rem = buf.position() % 4
        if (rem != 0) {
            val skip = 4 - rem
            if (buf.remaining() >= skip) {
                buf.position(buf.position() + skip)
            }
        }
    }

    private class AuthOnlyConnection(
        private val ipc: com.hierynomus.smbj.share.Share,
        private val client: SMBClient,
    ) : SmbConnection {
        override fun openFile(remotePath: String): RemoteFileHandle {
            throw IOException("auth-only SMB connection has no disk share")
        }

        override fun listDir(remotePath: String): List<SmbEntry> {
            throw IOException("auth-only SMB connection has no disk share")
        }

        override fun close() {
            runCatching { ipc.close() }
            runCatching { client.close() }
        }
    }
}
