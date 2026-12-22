package com.varuna.opendash.protocol

/**
 * Any message, built and signed.
 *
 * [H4] signs one shape, the 20-byte CAN write, by differences from a recorded
 * one. This is the calculation those differences come from: `h4` is a CRC with
 * the reflected polynomial `0x9960034C`, started at the sequence number and run
 * over the padded data a little-endian word at a time, and `h8` the sum of the
 * same words. It rebuilds every message in [Recorded] byte for byte, which is
 * what `SignedTest` checks.
 */
object Signed {

    private const val POLYNOMIAL = 0x9960034C.toInt()
    private const val SEQUENCE = 0xFFFF

    fun message(op: Int, data: ByteArray): ByteArray {
        val out = ByteArray(Frame.stride(data.size))
        data.copyInto(out, Frame.HEADER)
        var h4 = SEQUENCE
        var h8 = 0
        for (at in Frame.HEADER until out.size step 4) {
            val word = Frame.le32(out, at)
            h8 += word
            h4 = h4 xor word
            repeat(32) { h4 = if (h4 and 1 != 0) (h4 ushr 1) xor POLYNOMIAL else h4 ushr 1 }
        }
        Frame.putLe32(out, 0, SEQUENCE)
        Frame.putLe32(out, 4, h4)
        Frame.putLe32(out, 8, h8)
        out[12] = op.toByte()
        out[13] = data.size.toByte()
        out[14] = (data.size ushr 8).toByte()
        out[15] = Frame.checksum(op, data.size).toByte()
        return out
    }
}
