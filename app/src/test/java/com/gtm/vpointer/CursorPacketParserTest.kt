package com.gtm.vpointer

import org.junit.Assert.assertEquals
import org.junit.Test

/** CursorPacketParser：TCP 6535/6536 与 USB 直连共用的 11B 光标包组帧。 */
class CursorPacketParserTest {

    private fun packet(x: Int, y: Int, state: Int): ByteArray {
        val b = ByteArray(11)
        b[0] = 0x55; b[1] = 0xAA.toByte()
        for (i in 0 until 4) {
            b[2 + i] = (x ushr (8 * i)).toByte()
            b[6 + i] = (y ushr (8 * i)).toByte()
        }
        b[10] = state.toByte()
        return b
    }

    private fun collect(): Pair<CursorPacketParser, MutableList<List<Int>>> {
        val out = mutableListOf<List<Int>>()
        return CursorPacketParser { x, y, s, d -> out += listOf(x, y, s, d) } to out
    }

    @Test fun wholePackets() {
        val (p, out) = collect()
        val buf = packet(100, 200, 1) + packet(-5, 70000, 3)
        p.feed(buf, buf.size)
        assertEquals(listOf(listOf(100, 200, 1, 0), listOf(-5, 70000, 1, 1)), out)
    }

    @Test fun splitAtEveryBoundary() {
        val pk = packet(1234, 5678, 3)
        for (cut in 1 until pk.size) {
            val (p, out) = collect()
            p.feed(pk.copyOfRange(0, cut), cut)
            p.feed(pk.copyOfRange(cut, pk.size), pk.size - cut)
            assertEquals("cut=$cut", listOf(listOf(1234, 5678, 1, 1)), out)
        }
    }

    @Test fun garbageAndResync() {
        val (p, out) = collect()
        val buf = byteArrayOf(1, 2, 0x55, 0x55) + packet(7, 8, 1).copyOfRange(1, 11) + byteArrayOf(0x55, 0x11) + packet(9, 10, 0)
        p.feed(buf, buf.size)
        assertEquals(listOf(listOf(7, 8, 1, 0), listOf(9, 10, 0, 0)), out)
        assertEquals(1L, p.syncMisses)
    }

    @Test fun resetDropsHalfPacket() {
        val (p, out) = collect()
        val pk = packet(1, 2, 1)
        p.feed(pk, 6)
        p.reset()
        val next = packet(3, 4, 1)
        p.feed(next, next.size)
        assertEquals(listOf(listOf(3, 4, 1, 0)), out)
    }
}
