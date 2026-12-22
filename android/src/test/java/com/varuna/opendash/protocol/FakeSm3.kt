package com.varuna.opendash.protocol

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * An adapter with modules behind it, on a local socket, for tests of what
 * talks to one. It acknowledges every message, takes the CAN frame out of each
 * write, and pushes the modules' answers as frame deliveries.
 *
 * A module only goes on with a long answer when it is cleared **on the address
 * it is asked on**, as a real one does.
 */
class FakeSm3(
    /** How long a module takes to answer. */
    private val thinkMs: Long = 12,
    private val modules: List<Module>,
    private val kline: List<KModule> = emptyList(),
) : AutoCloseable {

    /**
     * A module on a K-line. It hears nothing until it is woken on its own pin
     * with its own kind of header, and forgets after [forgetsMs] of silence.
     */
    class KModule(
        val pin: Int,
        val address: Int,
        val mark: Int = 0,
        val forgetsMs: Long = 5000,
        /** 0 for a fast init; else the second key byte of a five-baud one. */
        val slowKey: Int = 0,
        val functional: Boolean = false,
        val reply: (String) -> List<String>,
    ) {
        internal var awakeUntil = 0L
        internal val left = ArrayDeque<String>()
    }

    /** The pin of the K-line channel, 0 while the channel is CAN. */
    @Volatile var pin = 0
        private set

    /** What a K-line message gets: a status, and the data of the answer. */
    private fun onKLine(op: Int, d: ByteArray): Pair<Int, ByteArray> {
        val now = System.currentTimeMillis()
        val nobody = 0x0B to ByteArray(0)
        fun say(m: KModule, hex: String) = 0 to byteArrayOf(0, 0x80.toByte(), 0xF1.toByte(), m.address.toByte()) +
            hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (pin == 0) return 0x06 to ByteArray(0)
        val onPin = kline.filter { it.pin == pin }
        if (op == 0x04) {
            val m = onPin.firstOrNull { it.slowKey != 0 && d[2] == 0x33.toByte() } ?: return nobody
            m.awakeUntil = now + m.forgetsMs
            val keys = if (m.slowKey == 0x08) byteArrayOf(8, 8) else byteArrayOf(m.slowKey.toByte(), 0x8F.toByte())
            return 0 to byteArrayOf(0xA0.toByte(), 0x28, 0, 0) + keys + byteArrayOf(0)
        }
        val from = if (op == 0x05) 15 else 0x15
        if (op != 0x05 && d.size == from) {
            val m = onPin.firstOrNull { it.left.isNotEmpty() } ?: return nobody
            return say(m, m.left.removeFirst())
        }
        val m = onPin.firstOrNull { m ->
            when {
                op == 0x05 -> m.slowKey == 0x08
                m.functional -> d[18] == 0xC0.toByte() && d[19] == 0x33.toByte()
                else -> d[19].toInt() and 0xff == m.address && (d[18].toInt() and 0xff) == (0x80 or m.mark)
            }
        } ?: return nobody
        val request = d.copyOfRange(from, d.size).joinToString("") { "%02X".format(it) }
        heard.add("K%d:%02X ".format(pin, m.address) + request)
        if (op == 0x01) {
            if (m.slowKey != 0) return nobody
            m.awakeUntil = now + m.forgetsMs
            return say(m, "C1EF8F")
        }
        if (now > m.awakeUntil) return nobody
        m.awakeUntil = now + m.forgetsMs
        m.left.clear()
        m.left.addAll(m.reply(request))
        return if (m.left.isEmpty()) nobody else say(m, m.left.removeFirst())
    }

    class Module(
        val asked: Int,
        val answers: Int,
        /** Hears the broadcast address as well. */
        val functional: Boolean = false,
        /** Where single frames of `A9 81` go, for a GM one. */
        val emits: Int = 0,
        val reply: (String) -> List<String>,
    )

    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val later = Executors.newSingleThreadScheduledExecutor { r -> Thread(r).apply { isDaemon = true } }
    private val held = HashMap<Int, List<ByteArray>>()
    val port: Int get() = server.localPort

    /** Every request that reached a module or a broadcast, as `7E0 22F190`. */
    val heard: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    init {
        thread(isDaemon = true) {
            try {
                while (true) {
                    val s = server.accept()
                    s.tcpNoDelay = true
                    serve(DataInputStream(s.getInputStream()), s.getOutputStream())
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun serve(input: DataInputStream, out: OutputStream) {
        try {
            while (true) {
                val head = ByteArray(Frame.HEADER)
                input.readFully(head)
                val len = Frame.le16(head, 13)
                val rest = ByteArray(Frame.stride(len) - Frame.HEADER)
                input.readFully(rest)
                val op = head[12].toInt() and 0xff
                if (op == 0x50) pin = if (rest[16] == 1.toByte() && len == 305) rest[21].toInt() else 0
                if (op in 0x01..0x05) {
                    val (status, data) = onKLine(op, rest.copyOf(len))
                    send(out, message(status, data))
                    continue
                }
                send(out, message(0x00, ByteArray(66)))
                if (len >= 19 && rest[0] == 0x60.toByte() && rest[1] == 0x80.toByte()) {
                    onFrame(out, Frame.le32(rest, 7), rest.copyOfRange(11, 19))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun onFrame(out: OutputStream, id: Int, frame: ByteArray) {
        // With the channel on a K-line nothing is on the bus.
        if (pin != 0) {
            heard.add("LOST %03X".format(id))
            return
        }
        val pci = frame[0].toInt() and 0xff
        if (pci shr 4 == 3) {
            synchronized(held) { held.remove(id) }?.let { frames ->
                val m = modules.first { it.asked == id }
                for (f in frames) send(out, delivery(m.answers, f))
            }
            return
        }
        if (pci shr 4 != 0) return
        val request = frame.copyOfRange(1, 1 + pci).joinToString("") { "%02X".format(it) }
        heard.add("%03X ".format(id) + request)
        for (m in modules) {
            if (id != m.asked && !(id == 0x7DF && m.functional)) continue
            later.schedule({
                for (answer in m.reply(request)) {
                    val bytes = answer.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    if (m.emits != 0 && bytes[0] == 0x81.toByte()) {
                        send(out, delivery(m.emits, bytes.copyOf(8)))
                    } else if (bytes.size <= 7) {
                        send(out, delivery(m.answers, H4.singleFrame(bytes)))
                    } else {
                        val first = ByteArray(8)
                        first[0] = (0x10 or (bytes.size shr 8)).toByte()
                        first[1] = bytes.size.toByte()
                        bytes.copyInto(first, 2, 0, 6)
                        val others = bytes.drop(6).chunked(7).mapIndexed { i, part ->
                            (listOf((0x20 or ((i + 1) and 0xf)).toByte()) + part).toByteArray().copyOf(8)
                        }
                        synchronized(held) { held[m.asked] = others }
                        send(out, delivery(m.answers, first))
                    }
                }
            }, thinkMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun delivery(id: Int, frame: ByteArray): ByteArray {
        val data = ByteArray(36 + 16)
        data[34] = 0x10
        Frame.putLe32(data, 36, 8)
        Frame.putLe32(data, 40, id)
        frame.copyInto(data, 44)
        return message(0xfe, data)
    }

    private fun message(op: Int, data: ByteArray): ByteArray {
        val out = ByteArray(Frame.stride(data.size))
        out[12] = op.toByte()
        out[13] = data.size.toByte()
        out[14] = (data.size shr 8).toByte()
        out[15] = Frame.checksum(op, data.size).toByte()
        data.copyInto(out, Frame.HEADER)
        return out
    }

    private fun send(out: OutputStream, bytes: ByteArray) = synchronized(this) {
        out.write(bytes)
        out.flush()
    }

    override fun close() {
        later.shutdownNow()
        server.close()
    }
}
