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
) : AutoCloseable {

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
                send(out, message(0x00, ByteArray(66)))
                if (len >= 19 && rest[0] == 0x60.toByte() && rest[1] == 0x80.toByte()) {
                    onFrame(out, Frame.le32(rest, 7), rest.copyOfRange(11, 19))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun onFrame(out: OutputStream, id: Int, frame: ByteArray) {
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
