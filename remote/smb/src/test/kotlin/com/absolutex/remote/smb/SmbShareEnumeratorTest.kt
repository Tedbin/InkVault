package com.absolutex.remote.smb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class SmbShareEnumeratorTest {

    @Test fun `bind pdu has valid dcerpc header and length`() {
        val pdu = SmbShareEnumerator.buildBindPdu()
        assertEquals(72, pdu.size)
        assertEquals(5.toByte(), pdu[0])
        assertEquals(11.toByte(), pdu[2]) // Bind
        assertEquals(0x03.toByte(), pdu[3]) // FIRST | LAST
    }

    @Test fun `netr share enum request pdu encodes opnum 15 and host`() {
        val pdu = SmbShareEnumerator.buildNetrShareEnumPdu("192.168.1.10")
        assertEquals(0.toByte(), pdu[2]) // Request
        val hdr = ByteBuffer.wrap(pdu).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(pdu.size, hdr.getShort(8).toInt() and 0xFFFF)
        assertEquals(15, hdr.getShort(22).toInt() and 0xFFFF) // NetrShareEnum
    }

    @Test fun `parse filters special printer and hidden shares and preserves unicode disk shares`() {
        val stub = buildShareEnumStub(
            listOf(
                Triple("Comics", 0, "Manga library"),
                Triple("漫画", 0, ""),
                Triple("IPC$", 0x80000003.toInt(), "IPC Service"),
                Triple("ADMIN$", 0x80000000.toInt(), "Remote Admin"),
                Triple("print$", 0, "Printer Drivers"),
                Triple("LaserJet", 1, "Printer"),
            ),
        )
        val entries = SmbShareEnumerator.parseNetrShareEnumResponse(stub)
        assertEquals(listOf("Comics", "漫画"), entries.map { it.name })
        assertTrue(entries.all { it.isDirectory })
    }

    @Test fun `multi-fragment response reassembles stub cleanly`() {
        val stub = buildShareEnumStub(listOf(Triple("Books", 0, "Shelf")))
        val split = stub.size / 2
        val frag1 = wrapResponseFragment(stub.copyOfRange(0, split), flags = 0x01)
        val frag2 = wrapResponseFragment(stub.copyOfRange(split, stub.size), flags = 0x02)

        val out = ByteArrayOutputStream()
        assertEquals(false, SmbShareEnumerator.appendResponseFragment(frag1, out))
        assertEquals(true, SmbShareEnumerator.appendResponseFragment(frag2, out))
        val entries = SmbShareEnumerator.parseNetrShareEnumResponse(out.toByteArray())
        assertEquals(listOf("Books"), entries.map { it.name })
    }

    private fun wrapResponseFragment(payload: ByteArray, flags: Int): ByteArray {
        val total = 24 + payload.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(5).put(0).put(2).put(flags.toByte())
        buf.put(byteArrayOf(0x10, 0x00, 0x00, 0x00))
        buf.putShort(total.toShort())
        buf.putShort(0) // auth_length
        buf.putInt(2) // call_id
        buf.putInt(payload.size) // alloc_hint
        buf.putShort(0) // context_id
        buf.put(0).put(0) // cancel_count + reserved
        buf.put(payload)
        return buf.array()
    }

    private fun buildShareEnumStub(shares: List<Triple<String, Int, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        fun putInt(v: Int) {
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
            out.write(b)
        }
        fun putNdrString(s: String) {
            val withNul = s + "\u0000"
            val bytes = withNul.toByteArray(StandardCharsets.UTF_16LE)
            putInt(withNul.length) // maxCount
            putInt(0) // offset
            putInt(withNul.length) // actualCount
            out.write(bytes)
            val pad = (4 - (bytes.size % 4)) % 4
            repeat(pad) { out.write(0) }
        }

        putInt(1) // level
        putInt(1) // union switch
        putInt(0x00020000) // container ref
        putInt(shares.size) // entriesRead
        putInt(0x00020004) // buffer ref
        putInt(shares.size) // maxCount
        var refId = 0x00020008
        for ((_, type, _) in shares) {
            putInt(refId)
            refId += 4
            putInt(type)
            putInt(refId)
            refId += 4
        }
        for ((name, _, remark) in shares) {
            putNdrString(name)
            putNdrString(remark)
        }
        putInt(shares.size) // totalEntries
        putInt(0) // resumeHandle ptr
        putInt(0) // WERR_OK
        return out.toByteArray()
    }
}
