package com.varuna.opendash.protocol

/**
 * Modules on a K-line (ISO 14230 and ISO 9141) and the messages that reach them.
 *
 * The adapter does the line itself: it wakes the module, frames each request
 * with its header and checksum, and hands back the answer without them. What
 * the tester says is which pin, which address and which timings.
 *
 * Everything here was read out of the manufacturer's libraries, and the
 * messages it builds are the ones its software put on the wire in a capture
 * (see `KLineTest`). The **answers** are another matter: no capture has a car
 * with a K-line in it, so their layout is what the library does with them and
 * has not been seen from a real module.
 *
 * A module is named by one number everywhere in this app, and on CAN that is
 * its request id. Here it is the pin of the diagnostic connector and the
 * module's address on it, above a mark no CAN id reaches: `40000C98` is
 * address 98 on pin 12. The pin belongs in it because a Hyundai has three
 * K-lines (engine on 7, ABS on 8, body on 12) and address C0 is a different
 * module on two of them.
 */
object KLine {

    private const val MARK = 0x40000000

    fun address(pin: Int, target: Int): Int = MARK or (pin shl 8) or target

    /** False for the negative markers of Diagnostics, which have every high bit. */
    fun isKLine(module: Int): Boolean = module > 0 && module and MARK != 0

    fun pinOf(module: Int): Int = (module ushr 8) and 0x0f

    fun targetOf(module: Int): Int = module and 0xff

    /** How a screen names it: `K12:98`. */
    fun text(module: Int): String =
        "K" + pinOf(module) + ":" + targetOf(module).toString(16).uppercase().padStart(2, '0')

    /** OBD on a car without CAN: whoever answers address 33 on pin 7. */
    val OBD: Int = address(7, 0x33)

    /** How to talk to a module once its address is known. */
    data class Link(
        val tester: Int = 0xF1,
        /** The low bit of the header's format byte, in the first message and in the rest. */
        val markFirst: Boolean = false,
        val markRest: Boolean = false,
        /** The pin of the L line, 0 for a car that has none. */
        val lPin: Int = 0,
        /** The second and the fifth of the library's timings, milliseconds. */
        val quietMs: Int = 5,
        val gapMs: Int = 65,
        /** Asked by function and not by address: OBD. */
        val functional: Boolean = false,
    ) {
        /** What makes two links different ways to say the same thing, timings aside. */
        internal val manner get() = copy(quietMs = 0, gapMs = 0)
    }

    /** OBD: no L line needed by any car since the nineties, but the tools drive it. */
    internal val OBD_LINK = Link(lPin = 15, quietMs = 7, gapMs = 100, functional = true)

    /**
     * A link from the `rx` column of a catalogue's `kline.tsv.gz`: quiet in
     * bits 0-3, gap 4-15, tester 16-23, the two format bits 24 and 25, L pin 26-29.
     */
    fun link(packed: Int): Link = Link(
        tester = (packed ushr 16) and 0xff,
        markFirst = packed and (1 shl 24) != 0,
        markRest = packed and (1 shl 25) != 0,
        lPin = (packed ushr 26) and 0x0f,
        quietMs = packed and 0x0f,
        gapMs = (packed ushr 4) and 0xfff,
    )

    /**
     * The ways to try at an address several definitions share: one of each
     * manner, with the slowest timings any of them asks for.
     */
    fun links(packed: Collection<Int>): List<Link> =
        packed.map { link(it) }.groupBy { it.manner }.values.map { same ->
            same.first().copy(quietMs = same.maxOf { it.quietMs }, gapMs = same.maxOf { it.gapMs })
        }.ifEmpty { listOf(Link()) }

    // ── messages ──────────────────────────────────────────────────────────

    internal const val OP_FAST_INIT = 0x01
    internal const val OP_EXCHANGE = 0x02
    internal const val OP_SLOW_INIT = 0x04
    internal const val OP_ISO9141 = 0x05
    internal const val OP_CONFIGURE = 0x50
    internal const val OP_LINE = 0x53

    /** The status of an answer that says nobody spoke. */
    internal const val NOBODY = 0x0B

    /** How long the adapter waits for a module, once a session is up and while looking for one. */
    internal const val ANSWER_MS = 1000
    internal const val LOOK_MS = 400

    /** The channel block: the first UART on [module]'s pin at 10400 baud, CAN off. */
    internal fun configure(module: Int, link: Link): ByteArray {
        val d = ByteArray(305)
        d[16] = 1
        d[17] = BAUD.toByte()
        d[18] = (BAUD ushr 8).toByte()
        d[21] = pinOf(module).toByte()
        d[22] = pinOf(module).toByte()
        d[23] = link.lPin.toByte()
        d[24] = 3
        d[25] = 8
        // Which answers it hands over: to this tester, and from this module.
        // By function the module that answers is not the address asked.
        d[27] = if (link.functional) 1 else 3
        if (!link.functional) d[34] = targetOf(module).toByte()
        d[35] = link.tester.toByte()
        if (link.functional) d[36] = 0x6B
        return Signed.message(OP_CONFIGURE, d)
    }

    internal val CONNECT = Signed.message(OP_LINE, byteArrayOf(0x03, 0))
    internal val DISCONNECT = Signed.message(OP_LINE, byteArrayOf(0x01, 0))

    /** Wake the module with the 25 ms pulse, and StartCommunication. */
    internal fun fastInit(module: Int, link: Link, answerMs: Int): ByteArray =
        Signed.message(OP_FAST_INIT, kwp(module, link, answerMs, byteArrayOf(0x81.toByte()), first = true))

    /** A request in an open session; without a [request], one more answer to the last. */
    internal fun exchange(module: Int, link: Link, request: ByteArray?): ByteArray =
        Signed.message(OP_EXCHANGE, kwp(module, link, ANSWER_MS, request ?: ByteArray(0), first = false))

    private fun kwp(module: Int, link: Link, answerMs: Int, request: ByteArray, first: Boolean): ByteArray {
        val d = ByteArray(0x15 + request.size)
        d[1] = 1
        if (first) {
            put16(d, 2, 300)       // idle
            put16(d, 4, 25)        // low
            put16(d, 6, 50)        // from the start of low to the request
        }
        put16(d, 8, answerMs)
        put16(d, 10, link.quietMs)
        put16(d, 12, if (link.functional) 100 else 300)
        put16(d, 14, 20)
        put16(d, 16, link.gapMs)
        if (request.isNotEmpty()) {
            val mark = if (first) link.markFirst else link.markRest
            d[18] = ((if (link.functional) 0xC0 else 0x80) or (if (mark) 1 else 0)).toByte()
            d[19] = targetOf(module).toByte()
            d[20] = link.tester.toByte()
            request.copyInto(d, 0x15)
        }
        return d
    }

    /** Wake address 33 at five baud, for the cars before fast init. As captured. */
    internal fun slowInit(module: Int): ByteArray {
        val d = ByteArray(0x15)
        d[2] = targetOf(module).toByte()
        d[3] = 8
        d[4] = 1
        intArrayOf(300, 500, 300, 300, 35, 50).forEachIndexed { i, v -> put16(d, 5 + 2 * i, v) }
        Frame.putLe32(d, 17, 200_000)
        return Signed.message(OP_SLOW_INIT, d)
    }

    /** An OBD request with ISO 9141's fixed header, `68 6A F1`. */
    internal fun iso9141(request: ByteArray): ByteArray {
        val d = ByteArray(15 + request.size)
        d[1] = 0xFF.toByte()
        intArrayOf(100, 7, 100, 20, 100).forEachIndexed { i, v -> put16(d, 2 + 2 * i, v) }
        d[12] = 0x68
        d[13] = 0x6A
        d[14] = 0xF1.toByte()
        request.copyInto(d, 15)
        return Signed.message(OP_ISO9141, d)
    }

    /**
     * Whether the key bytes of a slow init say ISO 14230. They are 8F and a
     * byte that varies there, and 08 08 or 94 94 in ISO 9141.
     */
    internal fun speaksKwp(answer: ByteArray): Boolean? {
        if (answer.size < 6) return null
        return (answer[5].toInt() and 0xff) == 0x8F || (answer[4].toInt() and 0xff) == 0x8F
    }

    /** What the module said, past the adapter's four bytes of header. */
    internal fun service(answer: ByteArray): ByteArray? =
        if (answer.size > 4) answer.copyOfRange(4, answer.size) else null

    private const val BAUD = 10400

    private fun put16(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte()
        b[at + 1] = (v ushr 8).toByte()
    }
}
