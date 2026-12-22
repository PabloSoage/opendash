package com.varuna.opendash.data

import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream

/**
 * The ECU definitions of a catalogue whose answers carry many values each.
 *
 * `parameters.tsv` can say one thing: the value is the whole answer to
 * `22 <DID>`. That fits GM, VW and Porsche. A Hyundai engine answers
 * `22 E0 01` with thirty values in one message, at different bytes, some of
 * them two bits wide, some little-endian; a PSA or Mitsubishi one does the
 * same with `21 <id>`. Of Hyundai's 87 735 live values the old format could
 * hold 22, which is why that catalogue looked empty.
 *
 * These files, written by the catalogue's own tools:
 *
 *  - `ecus.tsv.gz`: one line per ECU definition, with its CAN pair and where
 *    its blocks are in the pack;
 *  - `fitted.tsv.gz`: which definition each vehicle has;
 *  - `kline.tsv.gz`: as `ecus.tsv.gz`, for the modules on a K-line, with the
 *    request for their faults as one more column. Apart because a version of
 *    this app that does not know K-lines would ask them on CAN;
 *  - `ecus.pack`: gzip members one after another. Only the member of the ECU
 *    on screen is ever read, so a marque of 46 000 definitions costs no more
 *    to open than one of ten.
 */
class EcuPack private constructor(private val file: File, val ecus: Map<String, Ecu>, val fitted: List<Fitted>) {

    class Ecu(
        val id: String,
        val name: String,
        /**
         * Where it is asked and where it answers. Neither follows from the
         * other. On a K-line, the module and the way to wake it: see
         * [com.varuna.opendash.protocol.KLine].
         */
        val tx: Int,
        val rx: Int,
        internal val valuesAt: Long,
        internal val valuesLength: Int,
        internal val faultsAt: Long,
        internal val faultsLength: Int,
        val values: Int,
        val faults: Int,
        /** How it is asked for its faults, where the catalogue says: K-line modules. */
        val faultRequest: ByteArray? = null,
    )

    class Fitted(val model: String, val module: String, val variant: String, val ecu: String)

    private val cache = object : LinkedHashMap<Long, List<Catalogue.Parameter>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<Catalogue.Parameter>>) = size > KEPT
    }

    /** The values [ecu] can be asked for. */
    @Synchronized
    fun valuesOf(ecu: Ecu): List<Catalogue.Parameter> {
        if (ecu.valuesLength == 0) return emptyList()
        return cache.getOrPut(ecu.valuesAt) { parseValues(block(ecu.valuesAt, ecu.valuesLength)) }
    }

    /** The fault codes [ecu] can store, as the catalogue writes them, with their text. */
    fun faultsOf(ecu: Ecu): Map<String, String> {
        if (ecu.faultsLength == 0) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in block(ecu.faultsAt, ecu.faultsLength)) {
            val c = line.split('\t')
            if (c.size < 3 || c[0] != "D") continue
            // The same code can be listed once per symptom.
            out[c[1]] = out[c[1]]?.let { if (c[2] in it) it else it + " / " + c[2] } ?: c[2]
        }
        return out
    }

    private fun block(at: Long, length: Int): List<String> {
        val bytes = ByteArray(length)
        RandomAccessFile(file, "r").use { it.seek(at); it.readFully(bytes) }
        return GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader().readLines()
    }

    companion object {
        private const val KEPT = 64

        /** The files of a pack for [suffix] ("" or ".es"), to be downloaded together. */
        fun files(suffix: String) = listOf("ecus$suffix.tsv.gz", "ecus$suffix.pack")
        const val FITTED = "fitted.tsv.gz"
        const val KLINE = "kline.tsv.gz"

        fun open(directory: File, suffix: String = ""): EcuPack? {
            val (index, pack) = files(suffix).map { File(directory, it) }.takeIf { f -> f.all { it.isFile } }
                ?: files("").map { File(directory, it) }.takeIf { f -> f.all { it.isFile } }
                ?: return null
            val ecus = LinkedHashMap<String, Ecu>()
            // The K-line ones have English names only, and their blocks are in
            // the English pack: a translated one goes without them.
            val kline = File(directory, KLINE).takeIf { it.isFile && pack.name == files("")[1] }
            for (list in listOfNotNull(index, kline)) rows(list) { c ->
                if (c.size >= 10) {
                    ecus[c[0]] = Ecu(
                        c[0], c[1].intern(), c[2].toInt(16), c[3].toInt(16), c[4].toLong(), c[5].toInt(),
                        c[6].toLong(), c[7].toInt(), c[8].toInt(), c[9].toInt(),
                        c.getOrNull(10)?.takeIf { it.isNotEmpty() }?.let { hex(it) },
                    )
                }
            }
            val fitted = ArrayList<Fitted>()
            val list = File(directory, FITTED)
            if (list.isFile) rows(list) { c ->
                if (c.size >= 4 && c[3] in ecus) fitted.add(Fitted(c[0].intern(), c[1].intern(), c[2], c[3]))
            }
            return EcuPack(pack, ecus, fitted)
        }

        private fun rows(file: File, each: (List<String>) -> Unit) {
            GZIPInputStream(file.inputStream().buffered()).bufferedReader().useLines { lines ->
                lines.drop(1).forEach { each(it.split('\t')) }
            }
        }

        internal fun parseValues(lines: List<String>): List<Catalogue.Parameter> {
            val states = HashMap<String, HashMap<Long, String>>()
            for (line in lines) {
                if (!line.startsWith("S\t")) continue
                val c = line.split('\t')
                val value = c.getOrNull(2)?.toLongOrNull() ?: continue
                states.getOrPut(c[1]) { HashMap() }[value] = c.getOrNull(3).orEmpty()
            }
            return lines.mapNotNull { line ->
                val c = line.split('\t')
                if (c.size < 15 || c[0] != "L") return@mapNotNull null
                val request = hex(c[2]) ?: return@mapNotNull null
                val packed = Packed(
                    request = request,
                    at = c[3].toIntOrNull() ?: return@mapNotNull null,
                    bytes = c[4].toIntOrNull()?.takeIf { it in 1..8 } ?: return@mapNotNull null,
                    littleEndian = c[5] == "l",
                    shift = c[6].toIntOrNull() ?: 0,
                    bits = c[7].toIntOrNull()?.takeIf { it in 1..64 } ?: return@mapNotNull null,
                    signed = c[8] == "1",
                    factor = c[9].toDoubleOrNull() ?: 1.0,
                    offset = c[10].toDoubleOrNull() ?: 0.0,
                )
                Catalogue.Parameter(
                    key = c[2] + "@" + c[3],
                    name = c[1],
                    pid = packed.id,
                    bytes = packed.bytes,
                    formula = c[2] + "@" + c.subList(3, 11).joinToString(","),
                    unit = c[11],
                    min = c[12].toDoubleOrNull() ?: 0.0,
                    max = c[13].toDoubleOrNull() ?: 0.0,
                    packed = packed,
                    states = states[c[14]]?.takeIf { c[14].isNotEmpty() },
                )
            }
        }

        private fun hex(s: String): ByteArray? {
            if (s.length < 4 || s.length % 2 != 0) return null
            return ByteArray(s.length / 2) { i ->
                (s.substring(2 * i, 2 * i + 2).toIntOrNull(16) ?: return null).toByte()
            }
        }
    }
}

/** Where a value sits in the answer to [request], and what it is worth. */
class Packed(
    val request: ByteArray,
    /** Position in the whole answer, its service byte being 0. */
    val at: Int,
    val bytes: Int,
    val littleEndian: Boolean,
    val shift: Int,
    val bits: Int,
    val signed: Boolean,
    val factor: Double,
    val offset: Double,
) {
    private val service = request[0].toInt() and 0xff

    /** Bytes of an answer before its data: the service and what it echoes. */
    val header: Int get() = if (service == 0x22) 3 else 2

    /**
     * A number for [request], in the place an identifier has elsewhere.
     *
     * `22 <DID>` is the identifier itself. Anything else goes above 0xFFFF, so
     * local identifier 01 of service 21 is never taken for PID 01 or DID 0001.
     */
    val id: Int = if (service == 0x22 && request.size == 3) {
        ((request[1].toInt() and 0xff) shl 8) or (request[2].toInt() and 0xff)
    } else {
        var h = 0
        for (b in request) h = h * 257 + (b.toInt() and 0xff)
        0x10000 + (h and 0x3fffffff)
    }

    /** Whether an answer with [size] bytes of data reaches this value. */
    fun fits(size: Int): Boolean = at + bytes <= header + size

    fun decode(answer: ByteArray): Double? {
        if (at + bytes > answer.size) return null
        var raw = 0L
        for (i in 0 until bytes) {
            val b = answer[if (littleEndian) at + bytes - 1 - i else at + i]
            raw = (raw shl 8) or (b.toLong() and 0xff)
        }
        raw = raw ushr shift
        if (bits < 64) {
            raw = raw and ((1L shl bits) - 1)
            if (signed && raw and (1L shl (bits - 1)) != 0L) raw -= 1L shl bits
        }
        return raw * factor + offset
    }
}
