package com.varuna.opendash.obd

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Answers as the Cayenne's EDC17 (P1248, emulated) gave them on 17 December,
 * split the way the app splits them.
 */
class MultiReadTest {

    private fun hex(s: String) = s.split(' ').filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun eightIdentifiersSplitWithKnownWidths() {
        val r = hex("62 10 57 04 07 11 49 03 E8 10 26 14 5C 10 4C 08 4E 14 F5 FF 8C 13 3B 05 F3 10 47 00 00 11 48 16 C4")
        val ids = listOf(0x1057, 0x1149, 0x1026, 0x104C, 0x14F5, 0x133B, 0x1047, 0x1148)
        val got = Diagnostics.splitIdentifiers(r, ids, ids.associateWith { listOf(2) })!!
        assertEquals(8, got.size)
        assertArrayEquals(hex("04 07"), got[0x1057])
        assertArrayEquals(hex("FF 8C"), got[0x14F5])
        assertArrayEquals(hex("16 C4"), got[0x1148])
    }

    @Test
    fun anIdentifierTheModuleLacksIsSkipped() {
        // 0x12F8 was asked between the two and is not in the answer.
        val r = hex("62 10 57 04 06 11 49 03 E8")
        val got = Diagnostics.splitIdentifiers(r, listOf(0x1057, 0x12F8, 0x1149), mapOf(0x1057 to listOf(2), 0x1149 to listOf(2)))!!
        assertEquals(setOf(0x1057, 0x1149), got.keys)
    }

    @Test
    fun mixedWidthsSplit() {
        val r = hex("62 10 20 00 00 00 00 11 E6 00 00 03 DE 11 83 00 07 A1 20 11 84 FF F8 5E E0 11 E1 00 07 A1 20 10 57 04 07 11 49 03 E8 10 26 14 5C")
        val ids = listOf(0x1020, 0x11E6, 0x1183, 0x1184, 0x11E1, 0x1057, 0x1149, 0x1026)
        val w = mapOf(0x1020 to 4, 0x11E6 to 4, 0x1183 to 4, 0x1184 to 4, 0x11E1 to 4, 0x1057 to 2, 0x1149 to 2, 0x1026 to 2)
        val got = Diagnostics.splitIdentifiers(r, ids, w.mapValues { listOf(it.value) })!!
        assertEquals(8, got.size)
        assertArrayEquals(hex("FF F8 5E E0"), got[0x1184])
    }

    @Test
    fun openWidthsAreOnlyTrustedWhenTheyLeaveOneReading() {
        val r = hex("62 10 57 04 07 11 49 03 E8")
        // Either width open: 0x1057 could swallow everything after it.
        assertNull(Diagnostics.splitIdentifiers(r, listOf(0x1057, 0x1149), emptyMap()))
        // The catalogue's widths settle it.
        val got = Diagnostics.splitIdentifiers(r, listOf(0x1057, 0x1149), mapOf(0x1057 to setOf(1, 2), 0x1149 to setOf(2)))!!
        assertArrayEquals(hex("03 E8"), got[0x1149])
        // A single identifier needs no width at all.
        assertArrayEquals(hex("04 06"), Diagnostics.splitIdentifiers(hex("62 10 57 04 06"), listOf(0x1057), emptyMap())!![0x1057])
    }

    @Test
    fun aWrongWidthFailsRatherThanShifting() {
        // 0x0105 answers in two bytes where the catalogue says one.
        val r = hex("62 01 03 00 01 05 00 00 01 06 00")
        assertNull(Diagnostics.splitIdentifiers(r, listOf(0x0103, 0x0105, 0x0106), mapOf(0x0103 to listOf(1), 0x0105 to listOf(1), 0x0106 to listOf(1))))
    }

    @Test
    fun laterPidsCarrySeveralQuantities() {
        // 01 61 62 63 70 78 7A and 01 6D 6B, as answered.
        fun v(id: Int, sub: Int, data: String) = Pids.byId.getValue(id).first { it.sub == sub }.value(hex(data))!!
        assertEquals(300.0, v(0x6D, 0, "03 0B B8 08 99 00 00 00 00 00 00"), 1e-9)
        assertEquals(220.1, v(0x6D, 1, "03 0B B8 08 99 00 00 00 00 00 00"), 1e-9)
        assertEquals(1000.0, v(0x70, 0, "03 0C 80 0C E3 00 00 00 00 00"), 1e-9)
        assertEquals(1030.9375, v(0x70, 1, "03 0C 80 0C E3 00 00 00 00 00"), 1e-9)
        assertEquals(149.7, v(0x78, 0, "0F 07 69 07 69 07 69 07 69"), 1e-9)
        assertEquals(-116.0, v(0x7A, 0, "01 FB 78 00 00 00 00"), 1e-9)
        assertEquals(580.0, v(0x63, 0, "02 44"), 1e-9)
        assertEquals("obd:109", Pids.byId.getValue(0x6D)[0].key)
        assertEquals("obd:109.1", Pids.byId.getValue(0x6D)[1].key)
        assertEquals("PID 6D.1", Pids.byId.getValue(0x6D)[1].identifier)
        assertEquals(11, Pids.width(0x6D))
    }

    @Test
    fun aPetrolEngineInTheStandardList() {
        fun v(id: Int, sub: Int, data: String) = Pids.byId.getValue(id).first { it.sub == sub }.value(hex(data))!!
        assertEquals(0.0, v(0x06, 0, "80"), 1e-9)
        assertEquals(-100.0, v(0x07, 0, "00"), 1e-9)
        assertEquals(10.0, v(0x0E, 0, "94"), 1e-9)
        assertEquals(0.45, v(0x14, 0, "5A FF"), 1e-9)
        assertEquals(1.0, v(0x34, 0, "80 00 80 00"), 1e-9)
        assertEquals(0.0, v(0x34, 1, "80 00 80 00"), 1e-9)
        assertEquals(-1.0, v(0x32, 0, "FF FC"), 1e-9)
        assertEquals(1.0, v(0x44, 0, "80 00"), 1e-9)
        assertEquals(12_345.6, v(0xA6, 0, "00 01 E2 40"), 1e-9)
        assertEquals(Pids.standard.size, Pids.standard.map { it.key }.toSet().size)
        for ((id, rows) in Pids.byId) assertEquals("width of %02X".format(id), 1, rows.map { it.bytes }.toSet().size)
    }
}
