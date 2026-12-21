package com.varuna.opendash.protocol

import java.io.ByteArrayOutputStream

/**
 * ISO-TP reassembly.
 *
 * An ELM327 hands a response back already joined, so the bridge has to do the
 * joining. The first byte says what a frame is:
 *
 * ```
 * 0x0X  single frame, X data bytes
 * 0x1X  first of several, 12-bit length in X and the next byte
 * 0x2X  consecutive
 * 0x3X  flow control, no payload
 * ```
 *
 * Exercised against 168 884 real frames from a factory-tool session, which
 * reassembled into 1133 packets.
 */
class IsoTp {

    private class Pending(val expected: Int) {
        val parts = ByteArrayOutputStream()

        /** Sequence number the next consecutive frame must carry, 1..15 then 0. */
        var next = 1
    }

    /**
     * A message whose consecutive frames came out of order since the last
     * [takeBroken], by sender. One frame lost on the way leaves a reassembly
     * that can never complete -- or worse, completes a frame later with every
     * byte after the hole shifted -- so it is dropped and reported instead.
     */
    private val broken = HashSet<Int>()

    private val open = HashMap<Int, Pending>()

    /** Feed one CAN frame; returns a packet when one completes. */
    fun push(id: Int, frame: ByteArray): ByteArray? {
        if (frame.isEmpty()) return null
        return when ((frame[0].toInt() and 0xff) shr 4) {
            0 -> {
                val n = frame[0].toInt() and 0x0f
                if (n == 0 || frame.size < 1 + n) null else frame.copyOfRange(1, 1 + n)
            }
            1 -> {
                if (frame.size < 2) return null
                val expected = ((frame[0].toInt() and 0x0f) shl 8) or (frame[1].toInt() and 0xff)
                val p = Pending(expected)
                p.parts.write(frame, 2, frame.size - 2)
                open[id] = p
                null
            }
            2 -> {
                val p = open[id] ?: return null
                if ((frame[0].toInt() and 0x0f) != p.next) {
                    open.remove(id)
                    broken.add(id)
                    return null
                }
                p.next = (p.next + 1) and 0x0f
                p.parts.write(frame, 1, frame.size - 1)
                if (p.parts.size() >= p.expected) {
                    open.remove(id)
                    p.parts.toByteArray().copyOfRange(0, p.expected)
                } else {
                    null
                }
            }
            else -> null
        }
    }

    fun reset() {
        open.clear()
        broken.clear()
    }

    /** Whether a message is half received, waiting for consecutive frames. */
    fun inProgress(): Boolean = open.isNotEmpty()

    /** Whether a message broke since the last call; clears the mark. */
    fun takeBroken(): Boolean {
        val any = broken.isNotEmpty()
        broken.clear()
        return any
    }

    companion object {
        /** Clear to send, no block limit, no separation time. */
        val FLOW_CONTROL: ByteArray = byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0)
    }
}
