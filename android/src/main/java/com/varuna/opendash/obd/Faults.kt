package com.varuna.opendash.obd

import java.util.Locale

/**
 * One fault as a module reports it, whichever protocol it speaks.
 *
 * [raw] is three bytes: the two of the SAE code and the failure type. OBD and
 * KWP2000 have no failure type and leave it out; [hasType] says so, because
 * type 00 is a real one ("no further information").
 */
data class Fault(val raw: Int, val hasType: Boolean, val kind: Kind, val status: Int = 0) {

    enum class Kind { CURRENT, STORED, PENDING, PERMANENT }

    /** `P0101`, five characters. */
    val sae: String = Dtc(raw ushr 8).code

    /** With its failure type where there is one: `P0101-1F`. */
    val code: String = if (hasType) sae + "-" + String.format(Locale.ROOT, "%02X", raw and 0xff) else sae

    /** The three bytes in hex, which is how VW group and Porsche texts are keyed. */
    val hex: String = String.format(Locale.ROOT, "%06X", raw)
}

/** What asking one module for its faults gave. */
class ModuleFaults(val module: Int, val outcome: Outcome, val faults: List<Fault>) {
    enum class Outcome {
        /** It answered; [faults] may well be empty, and then it has none. */
        READ,

        /** It is there and does not do any of the services asked. */
        REFUSED,

        /** Nothing came back. Not the same thing as having no faults. */
        SILENT,
    }
}

/** Reading the fault lists apart, away from any socket. */
object FaultLists {

    private fun ByteArray.u(i: Int) = this[i].toInt() and 0xff

    /**
     * `59 02 <mask> (<code 3 bytes> <status>)*`, ISO 14229.
     *
     * Asked with every status bit, a module also lists codes whose only news is
     * that their test has not run since the memory was cleared (0x10, 0x40).
     * Those are not faults and are left out.
     */
    fun uds(r: ByteArray): List<Fault>? {
        if (r.size < 3 || r.u(0) != 0x59 || r.u(1) != 0x02) return null
        val out = ArrayList<Fault>()
        var i = 3
        while (i + 3 < r.size) {
            val raw = (r.u(i) shl 16) or (r.u(i + 1) shl 8) or r.u(i + 2)
            val s = r.u(i + 3)
            i += 4
            if (raw == 0) continue
            val kind = when {
                s and 0x01 != 0 -> Fault.Kind.CURRENT
                s and 0x08 != 0 -> Fault.Kind.STORED
                s and 0x04 != 0 -> Fault.Kind.PENDING
                else -> null
            } ?: continue
            out.add(Fault(raw, true, kind, s))
        }
        return out
    }

    /**
     * `58 <count> (<code 2 bytes> <status>)*`, KWP2000. Status bits 5 and 6
     * are the storage state: 3 is present now, 1 and 2 stored, 0 not there.
     */
    fun kwp(r: ByteArray): List<Fault>? {
        if (r.size < 2 || r.u(0) != 0x58) return null
        val out = ArrayList<Fault>()
        var i = 2
        while (i + 2 < r.size) {
            val raw = (r.u(i) shl 8) or r.u(i + 1)
            val s = r.u(i + 2)
            i += 3
            if (raw == 0) continue
            out.add(Fault(raw shl 8, false, if ((s shr 5) and 3 == 3) Fault.Kind.CURRENT else Fault.Kind.STORED, s))
        }
        return out
    }

    /** `53 <count> (<code 2 bytes>)*`: KWP2000 without a status, so all that is known is stored. */
    fun kwpPlain(r: ByteArray): List<Fault>? {
        if (r.size < 2 || r.u(0) != 0x53) return null
        return (2 until r.size - 1 step 2).map { (r.u(it) shl 8) or r.u(it + 1) }.filter { it != 0 }
            .map { Fault(it shl 8, false, Fault.Kind.STORED) }
    }

    /**
     * GMLAN `A9 81`: one frame a code, `81 <code 2> <type> <status>`, on the
     * address the module emits on, ended by a code of zero. Null when none
     * came at all. Status bit 1 is "current", bit 4 "history".
     */
    fun gmlan(frames: List<ByteArray>): List<Fault>? {
        val rows = frames.filter { it.size >= 5 && it.u(0) == 0x81 }
        if (rows.isEmpty()) return null
        return rows.filter { it.u(1) != 0 || it.u(2) != 0 }.map {
            val raw = (it.u(1) shl 16) or (it.u(2) shl 8) or it.u(3)
            val s = it.u(4)
            Fault(raw, true, if (s and 0x02 != 0) Fault.Kind.CURRENT else Fault.Kind.STORED, s)
        }
    }

    /** `43`/`47`/`4A` of OBD on CAN: a count, then two bytes a code. */
    fun obd(r: ByteArray, mode: Int, kind: Fault.Kind): List<Fault>? {
        if (r.isEmpty() || r.u(0) != mode + 0x40) return null
        // Without the count the length would be odd.
        val from = if (r.size > 1 && r.size % 2 == 0) 2 else 1
        return decodeDtcs(r.copyOfRange(from, r.size)).map { Fault(it.raw shl 8, false, kind) }
    }
}
