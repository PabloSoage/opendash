package com.varuna.opendash.protocol

import com.varuna.opendash.obd.Diagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Sm3FilterTest {
    @Test
    fun fixedSetIsTheNarrowedChannel() {
        assertTrue(keepsFixed(0x7E8))
        assertTrue(keepsFixed(0x7EF))
        assertTrue(keepsFixed(0x641))
        assertTrue(keepsFixed(0x5E8))
        assertTrue(keepsFixed(0x54F))
        // the Cayenne's PCM answers on 0x7DD, which the fixed set never passed
        assertFalse(keepsFixed(0x7DD))
        assertFalse(keepsFixed(0x77B))
    }

    @Test
    fun answersForFollowTheRequest() {
        // VW gateway pair: request + 8 or request + 0x6A
        assertEquals(listOf(0x77B, 0x7DD), Diagnostics.answersFor(0x773, Diagnostics.PAIRED))
        assertEquals(listOf(0x7E8), Diagnostics.answersFor(0x7E0, Diagnostics.responseIdFor(0x7E0)))
        assertEquals(emptyList<Int>(), Diagnostics.answersFor(Diagnostics.FUNCTIONAL, Diagnostics.ANY))
        assertEquals(Diagnostics.PAIRED, Diagnostics.responseIdFor(0x773))
    }
}
