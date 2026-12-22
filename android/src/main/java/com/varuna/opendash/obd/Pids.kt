package com.varuna.opendash.obd

import java.util.Locale

/**
 * The standard OBD-II parameters, mode 01. These are public — SAE J1979 — so
 * they ship with the app and work on any car, plugin or no plugin.
 *
 * Anything richer than this comes from a catalogue plugin.
 *
 * ## One PID, several quantities
 *
 * The later PIDs carry more than one number. `6D` is the commanded **and** the
 * actual rail pressure, with the fuel temperature after them; `70` is boost
 * commanded and measured; `78` is four exhaust temperatures. [bytes] is always
 * the width of the whole answer — that is what splitting a batched reply
 * needs — and [sub] says which of its quantities this row is. Row 0 keeps the
 * plain `obd:<id>` key every group written before this already uses.
 */
data class Pid(
    val id: Int,
    val bytes: Int,
    val name: String,
    val unit: String,
    val sub: Int = 0,
    val decode: (ByteArray) -> Double,
) {
    fun value(raw: ByteArray): Double? =
        if (raw.size < bytes) null else decode(raw)

    /** How the row is named in a selection, a group and a recording. */
    val key: String get() = if (sub == 0) "obd:$id" else "obd:$id.$sub"

    val identifier: String
        get() = if (sub == 0) String.format(Locale.ROOT, "PID %02X", id)
        else String.format(Locale.ROOT, "PID %02X.%d", id, sub)
}

private fun ByteArray.u(i: Int) = this[i].toInt() and 0xff
private fun ByteArray.w(i: Int) = u(i) * 256 + u(i + 1)
private fun ByteArray.s(i: Int) = w(i).let { if (it >= 0x8000) it - 0x10000 else it }

object Pids {

    val standard: List<Pid> = listOf(
        Pid(0x04, 1, "Calculated engine load", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x05, 1, "Engine coolant temperature", "°C") { it.u(0) - 40.0 },
        Pid(0x06, 1, "Short term fuel trim, bank 1", "%") { it.u(0) * 100.0 / 128 - 100 },
        Pid(0x07, 1, "Long term fuel trim, bank 1", "%") { it.u(0) * 100.0 / 128 - 100 },
        Pid(0x08, 1, "Short term fuel trim, bank 2", "%") { it.u(0) * 100.0 / 128 - 100 },
        Pid(0x09, 1, "Long term fuel trim, bank 2", "%") { it.u(0) * 100.0 / 128 - 100 },
        Pid(0x0A, 1, "Fuel pressure", "kPa") { it.u(0) * 3.0 },
        Pid(0x0B, 1, "Intake manifold pressure", "kPa") { it.u(0).toDouble() },
        Pid(0x0C, 2, "Engine speed", "rpm") { it.w(0) / 4.0 },
        Pid(0x0D, 1, "Vehicle speed", "km/h") { it.u(0).toDouble() },
        Pid(0x0E, 1, "Timing advance", "°") { it.u(0) / 2.0 - 64 },
        Pid(0x0F, 1, "Intake air temperature", "°C") { it.u(0) - 40.0 },
        Pid(0x10, 2, "Mass air flow", "g/s") { it.w(0) / 100.0 },
        Pid(0x11, 1, "Throttle position", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x14, 2, "Oxygen sensor 1, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x15, 2, "Oxygen sensor 2, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x16, 2, "Oxygen sensor 3, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x17, 2, "Oxygen sensor 4, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x18, 2, "Oxygen sensor 5, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x19, 2, "Oxygen sensor 6, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x1A, 2, "Oxygen sensor 7, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x1B, 2, "Oxygen sensor 8, voltage", "V") { it.u(0) / 200.0 },
        Pid(0x1F, 2, "Time since engine start", "s") { it.w(0).toDouble() },
        Pid(0x21, 2, "Distance with MIL on", "km") { it.w(0).toDouble() },
        Pid(0x22, 2, "Fuel rail pressure, relative to manifold", "kPa") { it.w(0) * 0.079 },
        Pid(0x23, 2, "Fuel rail pressure", "kPa") { it.w(0) * 10.0 },
        Pid(0x24, 4, "Oxygen sensor 1, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x25, 4, "Oxygen sensor 2, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x26, 4, "Oxygen sensor 3, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x27, 4, "Oxygen sensor 4, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x28, 4, "Oxygen sensor 5, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x29, 4, "Oxygen sensor 6, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x2A, 4, "Oxygen sensor 7, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x2B, 4, "Oxygen sensor 8, equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x2C, 1, "Commanded EGR", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x2D, 1, "EGR error", "%") { it.u(0) * 100.0 / 128 - 100 },
        Pid(0x2E, 1, "Commanded evaporative purge", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x2F, 1, "Fuel level", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x30, 1, "Warm-ups since codes cleared", "") { it.u(0).toDouble() },
        Pid(0x31, 2, "Distance since codes cleared", "km") { it.w(0).toDouble() },
        Pid(0x32, 2, "Evaporative system vapour pressure", "Pa") { it.s(0) / 4.0 },
        Pid(0x33, 1, "Barometric pressure", "kPa") { it.u(0).toDouble() },
        Pid(0x34, 4, "Oxygen sensor 1, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x34, 4, "Oxygen sensor 1, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x35, 4, "Oxygen sensor 2, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x35, 4, "Oxygen sensor 2, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x36, 4, "Oxygen sensor 3, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x36, 4, "Oxygen sensor 3, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x37, 4, "Oxygen sensor 4, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x37, 4, "Oxygen sensor 4, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x38, 4, "Oxygen sensor 5, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x38, 4, "Oxygen sensor 5, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x39, 4, "Oxygen sensor 6, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x39, 4, "Oxygen sensor 6, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x3A, 4, "Oxygen sensor 7, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x3A, 4, "Oxygen sensor 7, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x3B, 4, "Oxygen sensor 8, equivalence ratio (pump current)", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x3B, 4, "Oxygen sensor 8, pump current", "mA", sub = 1) { it.w(2) / 256.0 - 128 },
        Pid(0x3C, 2, "Catalyst temperature, bank 1 sensor 1", "°C") { it.w(0) / 10.0 - 40 },
        Pid(0x3D, 2, "Catalyst temperature, bank 2 sensor 1", "°C") { it.w(0) / 10.0 - 40 },
        Pid(0x3E, 2, "Catalyst temperature, bank 1 sensor 2", "°C") { it.w(0) / 10.0 - 40 },
        Pid(0x3F, 2, "Catalyst temperature, bank 2 sensor 2", "°C") { it.w(0) / 10.0 - 40 },
        Pid(0x42, 2, "Control module voltage", "V") { it.w(0) / 1000.0 },
        Pid(0x43, 2, "Absolute load", "%") { it.w(0) * 100.0 / 255 },
        Pid(0x44, 2, "Commanded equivalence ratio", "λ") { it.w(0) * 2.0 / 65536 },
        Pid(0x45, 1, "Relative throttle position", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x46, 1, "Ambient air temperature", "°C") { it.u(0) - 40.0 },
        Pid(0x47, 1, "Absolute throttle position B", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x48, 1, "Absolute throttle position C", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x49, 1, "Accelerator pedal D", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x4A, 1, "Accelerator pedal E", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x4B, 1, "Accelerator pedal F", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x4C, 1, "Commanded throttle", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x4D, 2, "Engine run time with MIL on", "min") { it.w(0).toDouble() },
        Pid(0x4E, 2, "Time since codes cleared", "min") { it.w(0).toDouble() },
        Pid(0x52, 1, "Ethanol in fuel", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x59, 2, "Fuel rail absolute pressure", "kPa") { it.w(0) * 10.0 },
        Pid(0x5A, 1, "Relative accelerator pedal position", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x5B, 1, "Hybrid battery charge", "%") { it.u(0) * 100.0 / 255 },
        Pid(0x5C, 1, "Engine oil temperature", "°C") { it.u(0) - 40.0 },
        Pid(0x5D, 2, "Fuel injection timing", "°") { it.w(0) / 128.0 - 210 },
        Pid(0x5E, 2, "Engine fuel rate", "l/h") { it.w(0) / 20.0 },
        Pid(0x61, 1, "Driver's demand engine torque", "%") { it.u(0) - 125.0 },
        Pid(0x62, 1, "Actual engine torque", "%") { it.u(0) - 125.0 },
        Pid(0x63, 2, "Engine reference torque", "Nm") { it.w(0).toDouble() },
        Pid(0x67, 3, "Engine coolant temperature, sensor 1", "°C") { it.u(1) - 40.0 },
        Pid(0x67, 3, "Engine coolant temperature, sensor 2", "°C", sub = 1) { it.u(2) - 40.0 },
        Pid(0x69, 7, "Commanded EGR A duty cycle", "%") { it.u(1) * 100.0 / 255 },
        Pid(0x69, 7, "Actual EGR A duty cycle", "%", sub = 1) { it.u(2) * 100.0 / 255 },
        Pid(0x69, 7, "EGR A error", "%", sub = 2) { (it.u(3) - 128) * 100.0 / 128 },
        Pid(0x6B, 5, "EGR temperature, sensor A1", "°C") { it.u(1) - 40.0 },
        Pid(0x6B, 5, "EGR temperature, sensor A2", "°C", sub = 1) { it.u(2) - 40.0 },
        // 10 kPa a bit, shown in bar: a rail is talked about in bar.
        Pid(0x6D, 11, "Commanded fuel rail pressure", "bar") { it.w(1) / 10.0 },
        Pid(0x6D, 11, "Fuel rail pressure", "bar", sub = 1) { it.w(3) / 10.0 },
        Pid(0x6D, 11, "Fuel rail temperature", "°C", sub = 2) { it.u(5) - 40.0 },
        // 1/32 kPa a bit, absolute, shown in hPa like the catalogue's own rows.
        Pid(0x70, 10, "Commanded boost pressure", "hPa") { it.w(1) * 0.3125 },
        Pid(0x70, 10, "Boost pressure", "hPa", sub = 1) { it.w(3) * 0.3125 },
        Pid(0x71, 6, "Commanded VGT position", "%") { it.u(1) * 100.0 / 255 },
        Pid(0x71, 6, "VGT position", "%", sub = 1) { it.u(2) * 100.0 / 255 },
        Pid(0x78, 9, "Exhaust gas temperature, bank 1 sensor 1", "°C") { it.w(1) / 10.0 - 40 },
        Pid(0x78, 9, "Exhaust gas temperature, bank 1 sensor 2", "°C", sub = 1) { it.w(3) / 10.0 - 40 },
        Pid(0x78, 9, "Exhaust gas temperature, bank 1 sensor 3", "°C", sub = 2) { it.w(5) / 10.0 - 40 },
        Pid(0x78, 9, "Exhaust gas temperature, bank 1 sensor 4", "°C", sub = 3) { it.w(7) / 10.0 - 40 },
        // Signed, 0.01 kPa a bit: hPa with a decimal.
        Pid(0x7A, 7, "DPF differential pressure", "hPa") { it.s(1) / 10.0 },
        Pid(0x7A, 7, "DPF inlet pressure", "hPa", sub = 1) { it.w(3) / 10.0 },
        Pid(0x7A, 7, "DPF outlet pressure", "hPa", sub = 2) { it.w(5) / 10.0 },
        Pid(0x83, 9, "NOx sensor 1 concentration", "ppm") { it.w(1).toDouble() },
        Pid(0x83, 9, "NOx sensor 2 concentration", "ppm", sub = 1) { it.w(3).toDouble() },
        Pid(0x8E, 1, "Engine friction torque", "%") { it.u(0) - 125.0 },
        Pid(0xA6, 4, "Odometer", "km") { (it.w(0) * 65536.0 + it.w(2)) / 10 },
    )

    /** Every row of a PID, by PID. */
    val byId: Map<Int, List<Pid>> = standard.groupBy { it.id }

    /** How wide a PID's answer is, which is what splitting a batch needs. */
    fun width(id: Int): Int? = byId[id]?.first()?.bytes

    /** The first row of a PID: its only one, for all but the later PIDs. */
    fun first(id: Int): Pid? = byId[id]?.first()

    /**
     * Which PIDs this car answers. Mode 01 PID 00 returns a bitmask for
     * 0x01..0x20, PID 0x20 for the next block, and so on, so a supported set
     * is four short requests rather than 96 guesses.
     */
    fun supported(masks: Map<Int, ByteArray>): Set<Int> {
        val out = HashSet<Int>()
        for ((base, mask) in masks) {
            if (mask.size < 4) continue
            val bits = (mask.u(0).toLong() shl 24) or (mask.u(1).toLong() shl 16) or
                (mask.u(2).toLong() shl 8) or mask.u(3).toLong()
            for (i in 0 until 32) {
                if (bits and (1L shl (31 - i)) != 0L) out.add(base + i + 1)
            }
        }
        return out
    }
}
