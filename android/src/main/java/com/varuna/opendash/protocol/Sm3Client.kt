package com.varuna.opendash.protocol

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A session with the SM3 over its own Wi-Fi.
 *
 * The device is a plain TCP server on 192.168.81.1:777 once the phone joins its
 * access point. Opening a channel means replaying, byte for byte, the sequence
 * the manufacturer's driver sends — the firmware checks the h4 fingerprint on
 * every message, so anything hand-rolled is refused.
 *
 * Two rules govern everything below, and both were learnt the hard way.
 *
 * **TCP is a stream, not a sequence of messages.** One `read` returns whatever
 * happened to arrive: half a message, three messages, a message and a half.
 * Treating a read as a message makes the greeting come back too short to hold a
 * serial number, and from then on every following read is offset by the
 * leftovers. So the socket feeds a buffer and messages are taken out of it by
 * length, never by read boundary.
 *
 * **Every reply carries op 0x00, whatever was asked.** Measured over the whole
 * factory capture: 1502 answers to `0x20`, 1387 to `0x1c`, 603 to `0x50`, 86 to
 * the greeting — all of them op 0x00. What tells them apart is only the order
 * they arrive in. Messages with op 0xfe are different: those are frame
 * deliveries the device sends unasked, interleaved with the answers.
 *
 * Together they explain a symptom worth writing down. Asking for the voltage
 * and reading back whatever was in the socket returns the answer to the
 * previous bus poll, whose first two bytes read as millivolts give **0.640 V**
 * — 1069 of the 1387 poll answers in the capture do exactly that. So: one
 * request at a time under a lock, then read until an op 0x00 arrives, stashing
 * any frames met on the way.
 */
class Sm3Client(
    /** Where the adapter answers. Editable: the firmware lets both change. */
    var host: String = DEFAULT_HOST,
    var port: Int = DEFAULT_PORT,
) {
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    /** Guards the socket. Every screen and the bridge share one link. */
    private val lock = ReentrantLock()

    /** Frames seen since the last drain, oldest first. */
    private val received = ConcurrentLinkedQueue<CanFrame>()

    /** Running total, so a poll can report its own yield without walking it. */
    private var stashed = 0

    /** Bytes read but not yet a whole message. */
    private val buffer = ByteArray(1 shl 16)
    private var used = 0

    /**
     * Bytes thrown away resynchronising, and what last went wrong. Both are
     * shown on the health screen: a link that works has zero and null, and a
     * link that is lying about working does not.
     */
    var resynchronised = 0
        private set
    var lastFault: String? = null
        private set

    /**
     * Answers that arrived with no request outstanding, dropped rather than
     * kept. Measured against the factory capture this should stay at zero:
     * 5597 of 5683 requests were answered exactly once and the 85 apparent
     * doubles are the same bytes captured twice, a retransmission rather than
     * the firmware speaking twice. A number that climbs here means that model
     * is wrong on this device, which is worth knowing before it shows up as a
     * voltage reading from the wrong answer.
     */
    var unpaired = 0
        private set

    /**
     * Called with the socket before it connects, so it can be pinned to a
     * particular network. Without it Android sends the packets out over mobile
     * data — the adapter's access point has no internet, so the system prefers
     * the other one — and the connection simply never arrives.
     */
    var bindSocket: ((Socket) -> Unit)? = null

    @Volatile private var drainRunning = false
    private var drainThread: Thread? = null

    data class CanFrame(val id: Int, val data: ByteArray) {
        override fun equals(other: Any?) =
            other is CanFrame && id == other.id && data.contentEquals(other.data)

        override fun hashCode() = id * 31 + data.contentHashCode()
    }

    class Identity(val serial: String, val firmware: String)

    val isConnected: Boolean get() = socket?.isConnected == true && socket?.isClosed == false

    /**
     * Open the socket and greet. Returns what the device says it is, which
     * doubles as proof the link works before anything else is attempted.
     */
    fun connect(timeoutMs: Int = 4000, attempts: Int = CONNECT_ATTEMPTS): Identity = lock.withLock {
        closeLocked()
        lastFault = null
        val s = openSocket(timeoutMs, attempts)
        s.soTimeout = READ_SLICE_MS
        s.tcpNoDelay = true
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()
        used = 0

        startDrain()

        val reply = exchangeLocked(Recorded.opening[0], timeoutMs.toLong())
        if (reply == null) {
            closeLocked()
            throw IOException("the adapter did not answer the greeting")
        }
        identity(reply)
    }

    /**
     * A connected socket. While the phone has no route to the adapter, which is
     * how it is for a moment after joining its Wi-Fi, it waits a second and
     * tries again, as the manufacturer's own library does. Any other failure is
     * final: only this one is known not to have reached the adapter.
     */
    private fun openSocket(timeoutMs: Int, attempts: Int): Socket {
        var left = attempts
        while (true) {
            val s = Socket()
            try {
                bindSocket?.invoke(s)
                s.connect(InetSocketAddress(host, port), timeoutMs)
                return s
            } catch (e: Exception) {
                try { s.close() } catch (_: Exception) {}
                if (--left <= 0 || !noRouteYet(e)) throw e
            }
            Thread.sleep(CONNECT_PAUSE_MS)
        }
    }

    /**
     * Replay the recorded opening: session, config, channel and filters.
     *
     * Every step is checked. Replaying the rest of the sequence after one has
     * gone unanswered is what leaves the device in a state where it stops
     * talking to anything, its own application included, until it is unplugged.
     */
    fun openChannel(narrow: Boolean = true) = lock.withLock {
        for (i in 1 until Recorded.opening.size) {
            if (exchangeLocked(Recorded.opening[i], STEP_TIMEOUT_MS) == null) {
                val at = "step $i of ${Recorded.opening.size}"
                closeLocked()
                throw IOException("the adapter stopped answering at $at of the opening")
            }
        }
        // Then narrow it. See Recorded.filteredChannel: the replayed opening
        // asks for the whole bus, and everything it hands over that nobody
        // asked for costs Wi-Fi, parsing and a race against our own answers.
        //
        // Not fatal if it is refused. A channel passing everything is the one
        // this app has always used and it works; a channel that would not
        // narrow is a slower session, not a broken one.
        if (narrow) {
            narrowed = exchangeLocked(Recorded.filteredChannel, STEP_TIMEOUT_MS) != null &&
                exchangeLocked(Recorded.opening[5], STEP_TIMEOUT_MS) != null &&
                exchangeLocked(Recorded.opening[6], STEP_TIMEOUT_MS) != null
        }
    }

    /**
     * Let answers on [ids] through as well.
     *
     * The fixed set covers the engine and the GM range. A module behind the
     * VW gateway answers on its request + 0x6A (the Cayenne's PCM: 0x773 asks,
     * 0x7DD answers), and PSA, Hyundai/Kia and Mitsubishi modules answer on
     * addresses of their own. Without this their answers were thrown away,
     * twice over: by [worthKeeping] and by the adapter's own filters.
     *
     * So the addresses a request waits for are added here before it is sent,
     * and if one of them falls outside the adapter's filters while the channel
     * is narrowed, the channel is widened back to the one that passes
     * everything: the last channel message of the opening and its two state
     * reads, which is exactly where [openChannel] without narrowing leaves it.
     */
    fun listen(ids: Collection<Int>) = lock.withLock {
        val fresh = ids.filter { !keepsFixed(it) && listening.add(it) }
        // On a K-line there is no CAN channel to widen: [toCanLocked] leaves
        // it wide when it opens it again.
        if (fresh.isNotEmpty() && narrowed && output != null && kline == null) {
            val n = Recorded.opening.size
            if ((n - 3 until n).all { exchangeLocked(Recorded.opening[it], STEP_TIMEOUT_MS) != null }) {
                narrowed = false
                onWidened?.invoke()
            }
        }
    }

    /** Called when [listen] widens the channel, so a screen can stop saying "filtered". */
    @Volatile
    var onWidened: (() -> Unit)? = null

    /** Answers outside the fixed set that some request has waited for. */
    private val listening: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** Whether the bus is filtered, so a screen can say which it is looking at. */
    @Volatile
    var narrowed: Boolean = false
        private set

    /** Poll once; returns how many frames arrived. */
    fun poll(): Int = lock.withLock {
        if (kline != null) return 0
        val before = stashed
        exchangeLocked(Recorded.read, STEP_TIMEOUT_MS)
        stashed - before
    }

    /**
     * Read what the device is sending, without asking it for anything.
     *
     * The adapter pushes. Measured over the factory session: 226 121 frame
     * blocks arrived unasked against 1744 polls the tool sent — 130 pushed for
     * every one requested, at 135 blocks a second on average and 639 while a
     * packet was streaming. The poll is a status read at roughly one a second
     * (median gap 1003 ms), not a way to fetch frames.
     *
     * That matters because a request used to wait for its answer by polling
     * every 10 millisecond, some ninety times what the manufacturer tool ever
     * sends, and it read the socket only while a poll was outstanding. This
     * reads the socket for its own sake, which is what the protocol actually
     * wants.
     *
     * Answers arriving with nobody waiting for them are counted and dropped.
     * Carrying one forward is what would make the next request read the
     * previous answer, and a battery that reads 0.640 V is what that looks
     * like from the outside.
     *
     * With [untilFrame] it returns as soon as there is a frame to look at,
     * [timeoutMs] then being only how long to wait for the first.
     */
    fun receive(timeoutMs: Long, untilFrame: Boolean = false): Int = lock.withLock {
        lastUsed = System.currentTimeMillis()
        if (output == null) return 0
        val before = stashed
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            // Somebody waiting for an answer wants it when it is here, not at
            // the end of the slice: with the wait fixed at 50 ms, a request the
            // engine answers in 12 took 50, and a segmented one 100 or more.
            // What has already been read is taken with it, so a burst still
            // comes out whole.
            if (untilFrame && received.isNotEmpty() && !messageWaiting()) break
            val msg = nextMessage(deadline) ?: break
            if (msg.op == OP_FRAMES) {
                for (f in framesIn(msg.data)) {
                    received.add(f)
                    stashed++
                }
            } else {
                unpaired++
            }
        }
        stashed - before
    }

    /**
     * The device's own voltages, from opcode 0x20.
     *
     * The answer is six bytes that appear nowhere else in the protocol. Read as
     * three little-endian u16, the first is the battery in millivolts: over one
     * recorded session it ran from 8765 while cranking to 14 674 with the
     * alternator charging, sitting at 12 348 with the engine off. That is where
     * ATRV comes from.
     *
     * The length is checked exactly rather than as a minimum. Six is what this
     * answer is; anything else is somebody else's answer, and accepting it is
     * how a battery reads 0.64 V.
     *
     * A message with no data is the one case where h4 needs no table: it is
     * simply seq, so this frame can be built rather than replayed.
     */
    fun voltages(): Voltages? = lock.withLock {
        val frame = ByteArray(Frame.HEADER)
        Frame.putLe32(frame, 0, 0x0000ffff)          // seq 0xffff, token 0
        Frame.putLe32(frame, 4, 0x0000ffff)          // len = 0, so h4 == seq
        frame[12] = OP_VOLTAGES.toByte()
        frame[15] = Frame.checksum(OP_VOLTAGES, 0).toByte()

        val reply = exchangeLocked(frame, STEP_TIMEOUT_MS) ?: return null
        if (reply.data.size != VOLTAGES_LENGTH) {
            lastFault = "voltage answer was ${reply.data.size} bytes, not $VOLTAGES_LENGTH"
            return null
        }
        Voltages(
            batteryMillivolts = Frame.le16(reply.data, 0),
            second = Frame.le16(reply.data, 2),
            flags = Frame.le16(reply.data, 4),
        )
    }

    /** The second field is unidentified; the flags take a handful of values. */
    class Voltages(val batteryMillivolts: Int, val second: Int, val flags: Int)

    /** Put a request on the bus as a single frame. The h4 is computed, not guessed. */
    fun send(canId: Int, payload: ByteArray) = lock.withLock {
        toCanLocked()
        exchangeLocked(H4.write(canId, payload), STEP_TIMEOUT_MS)
        Unit
    }

    /**
     * Put a whole CAN frame on the bus, PCI byte included.
     *
     * Flow control needs this: the channel this app opens carries a pass filter
     * rather than the factory tool's flow-control filters, so the device hands
     * over raw frames and answering a first frame is the tester's job.
     */
    fun sendFrame(canId: Int, frameBytes: ByteArray) = lock.withLock {
        toCanLocked()
        exchangeLocked(H4.writeFrame(canId, frameBytes), STEP_TIMEOUT_MS)
        Unit
    }

    fun drain(): List<CanFrame> {
        val out = ArrayList<CanFrame>()
        while (true) out.add(received.poll() ?: break)
        return out
    }

    /**
     * Hand the channel back before dropping the socket.
     *
     * Best effort, and short: if the device has already stopped answering there
     * is nothing to say to it, and the socket goes either way.
     *
     * Attempted whenever the socket is still open, which used not to be the
     * case. It used to be skipped whenever anything had gone wrong earlier in
     * the session, and that is precisely backwards: a single request that timed
     * out — an ordinary event — left a fault recorded, and every disconnect
     * from then on dropped the socket without a word. The device keeps the
     * session, and the next application to try, its own included, finds the
     * adapter refusing everything until it is unplugged. A link that is really
     * dead has no output stream by this point and the loop is skipped anyway.
     *
     * If the link had already gone, one fresh connection is opened for the sole
     * purpose of saying goodbye properly. That case used to be the normal one:
     * the adapter reset the socket the moment the app asked the car anything,
     * so by the time anyone pressed disconnect there was nothing left to send
     * the closing sequence down, and the adapter kept the session until it was
     * unplugged. Writes are signed correctly now and the link should not be
     * dying at all, but a goodbye that only works when nothing went wrong is
     * not much of a goodbye.
     */
    fun close() = lock.withLock {
        val saidGoodbye = releaseLocked()
        closeLocked()
        if (!saidGoodbye) {
            // Reentrant: connect and openChannel take this same lock.
            try {
                connect(RECONNECT_TO_RELEASE_MS, attempts = 1)
                openChannel()
                releaseLocked()
            } catch (_: Exception) {
                // Nothing more to try. The adapter may need unplugging, and
                // that is worth knowing rather than retrying forever.
            }
            closeLocked()
        }
    }

    /** Send the closing sequence. False if there was no live link to send it on. */
    private fun releaseLocked(): Boolean {
        if (output == null) return false
        return try {
            if (kline != null) exchangeLocked(KLine.DISCONNECT, CLOSE_TIMEOUT_MS)
            kline = null
            for (message in Recorded.closing) exchangeLocked(message, CLOSE_TIMEOUT_MS)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ── K-line ────────────────────────────────────────────────────────────

    /** A session with one module on a K-line. */
    private class Talk(val module: Int, val link: KLine.Link, val iso9141: Boolean) {
        var last = System.currentTimeMillis()
    }

    /**
     * The module the channel is set up for, null while it is CAN. The adapter
     * has one channel in this app, so talking to a K-line module takes it from
     * CAN and the next CAN message takes it back.
     */
    @Volatile private var kline: Talk? = null

    /** Whether the channel is on a K-line, where a CAN heartbeat has no business. */
    val onKLine: Boolean get() = kline != null

    /** How each module was woken last time, tried first the next. */
    private val woken = HashMap<Int, KLine.Link>()

    /** Whether [module] wakes up, in any of the ways of [links]. */
    fun wakes(module: Int, links: List<KLine.Link>): Boolean = lock.withLock {
        kline?.let { if (it.module == module && fresh(it)) return true }
        startLocked(module, links, KLine.LOOK_MS)
    }

    /**
     * Ask a K-line [module], waking it first if its session is not up, and
     * return the answer from its service byte on. Null when nobody answers.
     *
     * A module drops its session after five seconds without a request, and
     * says nothing about it. So one that has been quiet for [K_SESSION_MS] is
     * woken again before being asked, and one that stops answering in the
     * middle is woken once more. That also makes a heartbeat unnecessary.
     */
    fun askKLine(module: Int, links: List<KLine.Link>, request: ByteArray): ByteArray? = lock.withLock {
        val open = kline?.takeIf { it.module == module && fresh(it) }
        if (open != null) kAskLocked(open, request)?.let { return it }
        if (!startLocked(module, links, KLine.ANSWER_MS)) return null
        kline?.let { kAskLocked(it, request) }
    }

    private fun fresh(t: Talk) = System.currentTimeMillis() - t.last < K_SESSION_MS

    private fun kAskLocked(talk: Talk, request: ByteArray): ByteArray? {
        val deadline = System.currentTimeMillis() + K_PENDING_MS
        var message = if (talk.iso9141) KLine.iso9141(request) else KLine.exchange(talk.module, talk.link, request)
        var busy = 0
        while (true) {
            val reply = exchangeLocked(message, KLine.ANSWER_MS + K_SLACK_MS)
            if (reply == null) {
                // The adapter itself went quiet. Its answer may still come, and
                // starting over is what keeps the next request from taking it.
                talk.last = 0
                return null
            }
            talk.last = System.currentTimeMillis()
            if (reply.op != 0) {
                // Told to wait and still nothing: go on listening until P2* is over.
                if (reply.op == KLine.NOBODY && message.isMore(talk) && talk.last < deadline) continue
                if (reply.op != KLine.NOBODY) lastFault = "the adapter answered ${reply.op} on the K-line"
                return null
            }
            val r = KLine.service(reply.data) ?: return null
            val sid = request[0].toInt() and 0xff
            val said = r[0].toInt() and 0xff
            if (said != sid + 0x40 && !(said == 0x7F && r.size >= 2 && (r[1].toInt() and 0xff) == sid)) return null
            val code = if (r.size >= 3 && r[0] == 0x7F.toByte()) r[2].toInt() and 0xff else 0
            if (talk.last < deadline && !talk.iso9141) {
                if (code == 0x78) {
                    message = KLine.exchange(talk.module, talk.link, null)
                    continue
                }
                // Busy, repeat the request; or the routine is not complete.
                if ((code == 0x21 || code == 0x23) && busy++ < K_BUSY) {
                    Thread.sleep(if (code == 0x21) 100 else 300)
                    message = KLine.exchange(talk.module, talk.link, request)
                    continue
                }
            }
            return r
        }
    }

    private fun ByteArray.isMore(talk: Talk) = !talk.iso9141 && Frame.le16(this, 13) == 0x15

    /** Set the channel up for [module] and wake it. */
    private fun startLocked(module: Int, links: List<KLine.Link>, answerMs: Int): Boolean {
        val known = woken[module]?.takeIf { it in links }
        for (link in listOfNotNull(known) + links.filter { it != known }) {
            if (!toKLineLocked(module, link)) return false
            val reply = exchangeLocked(KLine.fastInit(module, link, answerMs), answerMs + K_SLACK_MS) ?: return false
            val said = if (reply.op == 0) KLine.service(reply.data) else null
            if (said != null && said[0] == 0xC1.toByte()) {
                kline = Talk(module, link, iso9141 = false)
                woken[module] = link
                return true
            }
            if (link.functional && slowLocked(module, link)) return true
        }
        return false
    }

    /** The other way in, five baud, which only OBD needs here. */
    private fun slowLocked(module: Int, link: KLine.Link): Boolean {
        val reply = exchangeLocked(KLine.slowInit(module), K_SLOW_MS) ?: return false
        if (reply.op != 0) return false
        val kwp = KLine.speaksKwp(reply.data) ?: return false
        kline = Talk(module, link, iso9141 = !kwp)
        return true
    }

    private fun toKLineLocked(module: Int, link: KLine.Link): Boolean {
        kline?.let { if (it.module == module && it.link == link) return true }
        // Out of whatever it is in, the way the library leaves a channel.
        exchangeLocked(if (kline == null) Recorded.closing[0] else KLine.DISCONNECT, STEP_TIMEOUT_MS)
        kline = Talk(module, link, iso9141 = false).also { it.last = 0 }
        for (message in listOf(
            KLine.configure(module, link), Recorded.opening[5], Recorded.opening[6], KLine.CONNECT,
        )) {
            val reply = exchangeLocked(message, STEP_TIMEOUT_MS)
            if (reply == null || reply.op != 0) {
                lastFault = "the adapter would not set up a K-line on pin ${KLine.pinOf(module)}"
                return false
            }
        }
        return true
    }

    /**
     * Back to CAN, by the end of the opening: channel, status, connect, filter.
     * Narrowed again only if it was, and nothing outside has been asked for.
     */
    private fun toCanLocked() {
        if (kline == null || output == null) return
        exchangeLocked(KLine.DISCONNECT, STEP_TIMEOUT_MS)
        kline = null
        for (i in CAN_FROM until Recorded.opening.size) {
            if (exchangeLocked(Recorded.opening[i], STEP_TIMEOUT_MS) == null) {
                fail("the adapter stopped answering on the way back to CAN")
                throw IOException(lastFault)
            }
        }
        if (narrowed) {
            narrowed = listening.isEmpty() &&
                exchangeLocked(Recorded.filteredChannel, STEP_TIMEOUT_MS) != null &&
                exchangeLocked(Recorded.opening[5], STEP_TIMEOUT_MS) != null &&
                exchangeLocked(Recorded.opening[6], STEP_TIMEOUT_MS) != null
            if (!narrowed) onWidened?.invoke()
        }
    }

    // ── the wire ──────────────────────────────────────────────────────────

    private fun closeLocked() {
        drainRunning = false
        drainThread?.interrupt()
        drainThread = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        input = null
        output = null
        used = 0
        kline = null
        received.clear()
    }

    /**
     * Write one message and wait for the answer to it.
     *
     * Answers all carry op 0x00, so the one that belongs to this request is
     * simply the next one; frame deliveries met on the way are kept rather than
     * discarded, which is what makes polling and asking share a socket without
     * stealing each other's replies.
     */
    private fun exchangeLocked(message: ByteArray, timeoutMs: Long): Frame.Message? {
        lastUsed = System.currentTimeMillis()
        val out = output ?: throw IOException("not connected")
        try {
            out.write(message)
            out.flush()
        } catch (e: IOException) {
            fail("write failed: " + (e.message ?: e.javaClass.simpleName))
            throw e
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val msg = nextMessage(deadline)
            if (msg == null) {
                lastFault = "no answer within ${timeoutMs} ms"
                return null
            }
            if (msg.op == OP_FRAMES) {
                for (f in framesIn(msg.data)) {
                    received.add(f)
                    stashed++
                }
                continue
            }
            return msg
        }
    }

    /** Whether the buffer already holds a whole message. */
    private fun messageWaiting(): Boolean {
        if (used < Frame.HEADER) return false
        val size = Frame.sizeAt(buffer, 0) ?: return true
        return used >= size
    }

    /** When somebody last asked or read, which is what keeps the drain away. */
    @Volatile private var lastUsed = 0L

    /** Take the next whole message out of the buffer, filling it as needed. */
    private fun nextMessage(deadline: Long): Frame.Message? {
        while (true) {
            if (used >= Frame.HEADER) {
                val size = Frame.sizeAt(buffer, 0)
                if (size == null) {
                    // Not a header. One byte at a time is the only honest way
                    // back: the stream has no marker to search for.
                    discard(1)
                    resynchronised++
                    continue
                }
                if (used >= size) {
                    val msg = Frame.decode(buffer, 0)?.first
                    discard(size)
                    if (msg != null) return msg
                    resynchronised += size
                    continue
                }
                if (size > buffer.size) {
                    val why = "a message of $size bytes does not fit the read buffer"
                    fail(why)
                    throw IOException(why)
                }
            }
            if (!fill(deadline)) return null
        }
    }

    /** Read once into the buffer. False means the deadline passed. */
    private fun fill(deadline: Long): Boolean {
        val inp = input ?: throw IOException("not connected")
        while (System.currentTimeMillis() < deadline) {
            if (used == buffer.size) {
                val why = "read buffer full with nothing that parses"
                fail(why)
                throw IOException(why)
            }
            val n = try {
                inp.read(buffer, used, buffer.size - used)
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                fail("read failed: " + (e.message ?: e.javaClass.simpleName))
                throw e
            }
            if (n < 0) {
                val why = "the adapter closed the connection"
                fail(why)
                throw IOException(why)
            }
            if (n > 0) {
                used += n
                return true
            }
        }
        return false
    }

    private fun discard(n: Int) {
        System.arraycopy(buffer, n, buffer, 0, used - n)
        used -= n
    }

    /** Record what went wrong and drop the link, so the device frees it. */
    private fun fail(why: String) {
        lastFault = why
        closeLocked()
    }

    /**
     * A 0xfe block: 32 bytes of block header, the frame count in the high
     * nibble of byte 34, then 16-byte records of len u32 | id u32 | 8 bytes.
     */
    private fun framesIn(data: ByteArray): List<CanFrame> {
        if (data.size < 36) return emptyList()
        val count = (data[34].toInt() and 0xff) shr 4
        val out = ArrayList<CanFrame>(count)
        for (i in 0 until count) {
            val o = 36 + i * 16
            if (o + 16 > data.size) break
            val len = Frame.le32(data, o)
            if (len !in 0..8) continue
            val id = Frame.le32(data, o + 4)
            if (!keepAll && !worthKeeping(id)) continue
            out.add(CanFrame(id, data.copyOfRange(o + 8, o + 8 + len)))
        }
        return out
    }

    /**
     * Whether a frame is worth putting in the queue at all.
     *
     * The channel this app opens carries a pass-everything filter, so the
     * adapter forwards the whole bus: measured on this car, 51 addresses and
     * about 1340 frames a second, of which four addresses matter. The factory
     * tool never sees any of it, because it installs real filters — 9 addresses
     * across a 29-minute session, 99.6 % of them the stream it asked for.
     *
     * Until the app installs filters of its own, throwing the rest away here is
     * where it costs least: one comparison instead of an allocation, a queue
     * entry and a copy per frame, on a phone, a thousand times a second.
     *
     * The four that matter are answers on 0x7E8..0x7EF and 0x640..0x65F, and
     * emitted packets on 0x5E8 and 0x540..0x55F.
     */
    private fun worthKeeping(id: Int): Boolean = keepsFixed(id) || id in listening

    /**
     * Hand over every frame instead, for a tool that wants to watch the bus.
     *
     * Nothing sets this today. It exists so that dropping frames is a decision
     * with a switch next to it rather than a silent floor.
     */
    var keepAll: Boolean = false

    /**
     * The greeting answer carries the serial at 0 and the firmware version at
     * 12, both as little-endian words shown in hexadecimal.
     *
     * The serial is a number whose **hexadecimal is the string**: read the four
     * bytes as a little-endian word, print it in hex, and that is the serial.
     * This used to be read as ASCII instead, and by an unhappy coincidence
     * those bytes can spell three printable characters followed by a newline,
     * so the app showed a plausible-looking serial that was three characters of
     * a seven-character number. What settles it is the adapter's own access
     * point, which calls itself `DIRECT-SCANMATIK-#<serial>`.
     *
     * The firmware follows the same convention, and this app had it wrong in
     * both directions at once. `98 11 00 00` at offset 12 is 0x1198, which is
     * the 1198 the manufacturer's own J2534 driver reports for this adapter,
     * alongside `HW:05` for the byte at 16 and the serial above. The 17204 the
     * app used to show came from reading a word at offset 28 in decimal, and
     * that word is not a version at all — it is the ASCII `4C` of the string
     * `TH4C` that sits in the middle of the greeting.
     *
     * A short answer used to come out as two question marks. It now says so:
     * the greeting is 66 bytes and anything else means the read is wrong, which
     * is worth knowing rather than hiding.
     */
    private fun identity(reply: Frame.Message): Identity {
        val d = reply.data
        if (d.size < 20) throw IOException("the greeting answer was ${d.size} bytes, expected 66")
        fun word(at: Int) = (Frame.le32(d, at).toLong() and 0xffffffffL)
            .toString(16).uppercase().trimStart('0').ifEmpty { "0" }
        return Identity(word(0), word(12))
    }

    /**
     * Keep reading the socket while nothing else is.
     *
     * The adapter pushes frame deliveries whether or not anyone asked: 135
     * blocks a second on average over the factory session. Nobody reading them
     * means the kernel receive buffer fills, the window goes to zero and the
     * link eventually dies — not the reset that used to end every attempt to
     * identify the car (that was a write the firmware refused, three
     * milliseconds after it went out), but a real way to lose a session that is
     * merely sitting idle on a screen.
     *
     * The lock is taken with [ReentrantLock.tryLock] and never waited for. That
     * is the whole design: if someone else holds it they are already reading
     * the socket, so there is nothing here to do, and a drain that queued up
     * behind every request would just halve the throughput of the thing it is
     * supposed to protect. Answers with nobody waiting are counted and dropped;
     * carrying one forward is how a request ends up reading the previous
     * answer.
     */
    private fun startDrain() {
        drainRunning = true
        drainThread?.interrupt()
        drainThread = kotlin.concurrent.thread(name = "sm3-drain", isDaemon = true) {
            while (drainRunning) {
                try {
                    // Not while a request is being waited for. Between two reads
                    // of that wait the lock is free for an instant, and taking
                    // it there held the answer back for a whole drain slice.
                    if (System.currentTimeMillis() - lastUsed > IDLE_MS && lock.tryLock()) {
                        try {
                            if (output != null) {
                                val deadline = System.currentTimeMillis() + DRAIN_SLICE_MS
                                while (System.currentTimeMillis() < deadline) {
                                    val msg = nextMessage(deadline) ?: break
                                    if (msg.op == OP_FRAMES) {
                                        for (f in framesIn(msg.data)) { received.add(f); stashed++ }
                                    } else {
                                        unpaired++
                                    }
                                }
                            }
                        } finally {
                            lock.unlock()
                        }
                    }
                    Thread.sleep(DRAIN_SLICE_MS)
                } catch (_: InterruptedException) { drainRunning = false }
                catch (_: Exception) { Thread.sleep(50) }
            }
        }
    }

    companion object {
        const val DEFAULT_HOST = "192.168.81.1"
        const val DEFAULT_PORT = 777

        /** The manufacturer's numbers for a network that is not up yet. */
        const val CONNECT_ATTEMPTS = 3
        const val CONNECT_PAUSE_MS = 1000L

        /** Whether a connection failed because the system had no way to send it. */
        internal fun noRouteYet(e: Throwable): Boolean =
            generateSequence(e) { it.cause }.take(8).any { cause ->
                cause is java.net.NoRouteToHostException ||
                    NO_ROUTE.any { cause.message?.contains(it, ignoreCase = true) == true }
            }

        private val NO_ROUTE = listOf("ENETUNREACH", "EHOSTUNREACH", "Network is unreachable")
        private const val OP_FRAMES = 0xfe

        /** Where in [Recorded.opening] the CAN channel starts, past the greeting. */
        private const val CAN_FROM = 11

        /** A K-line session is taken for dead after this long; P3max is 5 s. */
        private const val K_SESSION_MS = 4000L

        /** How long a module that said "wait" is waited for. */
        private const val K_PENDING_MS = 5000L
        private const val K_BUSY = 10

        /** The adapter's own time around a K-line exchange: wake-up, 255 bytes at 10400. */
        private const val K_SLACK_MS = 1500L

        /** An address at five baud is two seconds, and then the key bytes. */
        private const val K_SLOW_MS = 6000L
        private const val OP_VOLTAGES = 0x20
        private const val VOLTAGES_LENGTH = 6

        /** How long one socket read blocks before the deadline is rechecked. */
        /**
         * How long the background drain reads for, and how long it waits
         * afterwards. Equal on purpose: the drain is meant to be present, not
         * eager, and it only ever runs when nothing else holds the lock.
         */
        private const val DRAIN_SLICE_MS = 20L

        /** Nobody has touched the socket for this long: the drain may. */
        private const val IDLE_MS = 100L

        private const val READ_SLICE_MS = 10

        /** Long enough for a slow answer, short enough not to freeze a screen. */
        private const val STEP_TIMEOUT_MS = 2000L

        /** Saying goodbye is worth a moment, not a wait. */
        private const val CLOSE_TIMEOUT_MS = 400L

        /**
         * How long the goodbye-only reconnection may take. Short: this runs
         * while someone is leaving the screen, and failing to hand the adapter
         * back is better than making them wait for it.
         */
        private const val RECONNECT_TO_RELEASE_MS = 1500
    }
}

/**
 * The addresses the narrowed channel's filters pass, and so the ones kept
 * without anybody asking: answers on 0x7E8..0x7EF and 0x640..0x65F, emitted
 * packets on 0x5E8 and 0x540..0x55F (see [Recorded.filteredChannel]).
 */
internal fun keepsFixed(id: Int): Boolean =
    id in 0x7E8..0x7EF || id in 0x640..0x65F || id == 0x5E8 || id in 0x540..0x55F
