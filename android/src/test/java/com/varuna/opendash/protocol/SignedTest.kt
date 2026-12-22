package com.varuna.opendash.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Test

/** The signer against every message the manufacturer's driver was recorded sending. */
class SignedTest {

    @Test
    fun rebuildsEveryRecordedMessage() {
        val recorded = Recorded.opening + Recorded.closing + listOf(Recorded.filteredChannel, Recorded.read, Recorded.writeTemplate)
        for (m in recorded) {
            val sent = Frame.decode(m)!!.first
            // The padding is signed and is whatever was in the driver's buffer,
            // so it is put back before comparing: only the sum of what is ours.
            val padded = m.copyOfRange(Frame.HEADER, m.size)
            val mine = Signed.message(sent.op, padded)
            assertArrayEquals(m.copyOfRange(0, 12), mine.copyOfRange(0, 12))
            assertArrayEquals(m.copyOfRange(Frame.HEADER, m.size), mine.copyOfRange(Frame.HEADER, m.size))
        }
    }

    @Test
    fun headerCarriesTheLengthWithoutPadding() {
        val m = Signed.message(0x02, ByteArray(0x17) { it.toByte() })
        assertArrayEquals(ByteArray(0x17) { it.toByte() }, Frame.decode(m)!!.first.data)
        assertArrayEquals(H4.write(0x7E0, byteArrayOf(0x22, 0x10, 0x57)).let { w ->
            Signed.message(Frame.decode(w)!!.first.op, w.copyOfRange(16, w.size)).copyOfRange(0, 12)
        }, H4.write(0x7E0, byteArrayOf(0x22, 0x10, 0x57)).copyOfRange(0, 12))
    }
}
