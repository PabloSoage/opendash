package com.varuna.opendash.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IsoTpTest {

    private fun hex(s: String) = s.split(' ').filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun consecutiveFramesInOrderComplete() {
        val t = IsoTp()
        assertNull(t.push(0x7E8, hex("10 0E 62 10 57 04 07 11")))
        assertTrue(t.inProgress())
        assertNull(t.push(0x7E8, hex("21 49 03 E8 10 26 14 5C")))
        assertArrayEquals(hex("62 10 57 04 07 11 49 03 E8 10 26 14 5C"), t.push(0x7E8, hex("22 00 AA AA AA AA AA AA"))!!.copyOf(13))
        assertFalse(t.inProgress())
        assertFalse(t.takeBroken())
    }

    @Test
    fun aLostConsecutiveFrameBreaksTheMessageInsteadOfShiftingIt() {
        // 0x21 went missing on the way: 0x22 must not be taken as its continuation.
        val t = IsoTp()
        t.push(0x7E8, hex("10 14 62 10 57 04 07 11"))
        assertNull(t.push(0x7E8, hex("22 00 AA AA AA AA AA AA")))
        assertTrue(t.takeBroken())
        assertFalse(t.takeBroken())
        assertFalse(t.inProgress())
        // Nothing left half-open to swallow the next frame.
        assertNull(t.push(0x7E8, hex("23 00 00 00 00 00 00 00")))
    }

    @Test
    fun sequenceNumbersWrapAfterFifteen() {
        val t = IsoTp()
        // 6 + 16 * 7 bytes: consecutive frames 1..15, then 0.
        t.push(0x7E8, hex("10 76 00 00 00 00 00 00"))
        var out: ByteArray? = null
        for (i in 1..16) out = t.push(0x7E8, byteArrayOf((0x20 or (i and 0x0f)).toByte(), 1, 2, 3, 4, 5, 6, 7))
        assertFalse(t.takeBroken())
        assertTrue(out != null && out.size == 0x76)
    }
}
