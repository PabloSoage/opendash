package com.varuna.opendash.obd

import com.varuna.opendash.data.EcuPack
import com.varuna.opendash.data.Monitor
import com.varuna.opendash.data.PackedPoll
import com.varuna.opendash.protocol.FakeSm3
import com.varuna.opendash.protocol.Sm3Client
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The conversations of cars that are not GM, against modules on a socket. */
class OtherMakesTest {

    private fun <T> talk(vararg modules: FakeSm3.Module, block: (Diagnostics, FakeSm3) -> T): T =
        FakeSm3(modules = modules.toList()).use { fake ->
            val sm3 = Sm3Client("127.0.0.1", fake.port)
            sm3.connect()
            sm3.openChannel()
            try {
                block(Diagnostics(sm3), fake)
            } finally {
                sm3.close()
            }
        }

    private fun module(asked: Int, answers: Int, replies: Map<String, String>, functional: Boolean = false) =
        FakeSm3.Module(asked, answers, functional) { q -> listOf(replies[q] ?: ("7F" + q.take(2) + "31")) }

    @Test
    fun anAnswerIsTakenWhenItArrives() = talk(module(0x7E0, 0x7E8, mapOf("221057" to "6210570400"))) { d, _ ->
        repeat(3) { d.readDataByIdentifier(0x1057) }
        val t0 = System.nanoTime()
        repeat(20) { assertNotNull(d.readDataByIdentifier(0x1057)) }
        val each = (System.nanoTime() - t0) / 20e6
        println("a request answered in 12 ms takes %.1f ms".format(each))
        // The module's 12 ms and the socket's; it was 50 whatever the module took.
        assertTrue("$each ms a request", each < 40)
    }

    @Test
    fun aPsaModuleIsHeardAndClearedOnItsOwnAddresses() {
        val long = "61C7" + "0102030405060708090A0B0C0D0E"
        talk(module(0x744, 0x644, mapOf("21C78001" to long))) { d, _ ->
            val request = byteArrayOf(0x21, 0xC7.toByte(), 0x80.toByte(), 0x01)
            d.answerIds = mapOf(0x744 to setOf(0x644))
            val r = d.readWhole(request, 0x744)
            assertEquals(16, r?.size)
            assertEquals(0x0E, r!!.last().toInt())
        }
    }

    @Test
    fun aHyundaiAnswerGivesAllItsValuesForOneRequest() {
        // 62 E001 then: 1 pad, 6 battery, 7 pad.., 9-10 speed little-endian, 11 two 1-bit states
        val answer = "62E001" + "0000" + "00" + "B4" + "0000" + "100E" + "05"
        val rows = EcuPack.parseValues(
            listOf(
                "L\tBattery Voltage\t22E001\t6\t1\tb\t0\t8\t0\t0.0681\t0\tV\t0\t15.3\t",
                "L\tActual Engine Speed\t22E001\t9\t2\tl\t0\t16\t0\t0.25\t0\tRPM\t0\t8000\t",
                "L\tBrake\t22E001\t11\t1\tb\t2\t1\t0\t1\t0\t\t0\t0\td000",
                "L\tClutch\t22E001\t11\t1\tb\t1\t1\t0\t1\t0\t\t0\t0\td000",
                "L\tPast the end\t22E001\t40\t1\tb\t0\t8\t0\t1\t0\t\t0\t0\t",
                "S\td000\t0\tOFF",
                "S\td000\t1\tON",
            ),
        )
        assertEquals(5, rows.map { it.rowKey }.toSet().size)
        talk(module(0x7E0, 0x7E8, mapOf("22E001" to answer))) { d, fake ->
            val got = HashMap<String, Double?>()
            val targets = rows.map { p ->
                Monitor.Target(p.rowKey, p.name, p.unit, p.identifierText, packed = p.packed) { null }
            }
            fake.heard.clear()
            PackedPoll { m, r -> d.readWhole(r, m) }.lap(targets, { true }) { t, v -> got[t.name] = v }
            assertEquals(180 * 0.0681, got["Battery Voltage"]!!, 1e-9)
            assertEquals(900.0, got["Actual Engine Speed"]!!, 1e-9)
            assertEquals("ON", rows[2].stateOf(got["Brake"]!!))
            assertEquals("OFF", rows[3].stateOf(got["Clutch"]!!))
            assertNull(got["Past the end"])
            assertEquals(listOf("7E0 22E001"), fake.heard.filter { it.startsWith("7E0 22") })

            val sizes = d.probeWhole(rows.mapNotNull { it.packed }, 0x7E0)
            assertEquals(mapOf(0xE001 to 9), sizes)
            assertTrue(rows[1].fits(9))
            assertTrue(!rows[4].fits(9))
        }
    }

    @Test
    fun everyModuleThatAnswersABroadcastIsHeard() = talk(
        module(0x7E0, 0x7E8, mapOf("03" to "43040101011302990401", "07" to "4700"), functional = true),
        module(0x7E1, 0x7E9, mapOf("03" to "43010700", "07" to "47010715"), functional = true),
    ) { d, _ ->
        val found = d.obdFaults()!!
        assertEquals(listOf("P0101", "P0113", "P0299", "P0401"), found[0x7E0]!!.map { it.code })
        assertEquals(listOf("P0700", "P0715"), found[0x7E1]!!.map { it.code })
        assertEquals(Fault.Kind.PENDING, found[0x7E1]!![1].kind)
    }

    @Test
    fun nobodyAnsweringIsNotAnEmptyList() = talk { d, _ -> assertNull(d.obdFaults()) }

    @Test
    fun faultsOfAUdsModuleBehindTheGateway() = talk(
        module(0x773, 0x7DD, mapOf("1902FF" to "5902FF" + "106207" + "09" + "911A15" + "50" + "C10000" + "04")),
    ) { d, _ ->
        d.uds = true
        val r = d.moduleFaults(0x773)
        assertEquals(ModuleFaults.Outcome.READ, r.outcome)
        // The one whose test has merely not run yet is not a fault.
        assertEquals(listOf("106207", "C10000"), r.faults.map { it.hex })
        assertEquals(Fault.Kind.CURRENT, r.faults[0].kind)
        assertEquals("U0100-00", r.faults[1].code)
    }

    @Test
    fun faultsOfAKwpModule() = talk(
        FakeSm3.Module(0x7E1, 0x7E9) { q ->
            listOf(if (q == "1800FF00") "5802070060171520" else "7F" + q.take(2) + "11")
        },
    ) { d, _ ->
        d.uds = true
        val r = d.moduleFaults(0x7E1)
        assertEquals(listOf("P0700", "P1715"), r.faults.map { it.code })
        assertEquals(listOf(Fault.Kind.CURRENT, Fault.Kind.STORED), r.faults.map { it.kind })
    }

    @Test
    fun faultsOfAGmModuleComeOnTheAddressItEmitsOn() = talk(
        FakeSm3.Module(0x7E0, 0x7E8, emits = 0x5E8) { q ->
            if (q == "A98112") listOf("81010100" + "12", "8104010F" + "10", "8100000000") else emptyList()
        },
    ) { d, _ ->
        val r = d.moduleFaults(0x7E0)
        assertEquals(listOf("P0101-00", "P0401-0F"), r.faults.map { it.code })
        assertEquals(ModuleFaults.Outcome.SILENT, d.moduleFaults(0x243).outcome)
    }

    @Test
    fun aRefusalMeansThereIsSomebodyThere() = talk(module(0x7E0, 0x7E8, emptyMap())) { d, _ ->
        d.uds = true
        assertEquals(listOf(0x7E0), d.modulesPresent())
    }

    @Test
    fun aCarThatOnlySpeaksObdIsKnownByItsVin() {
        val vin = "WVWZZZ1KZ00000000"
        val hex = vin.map { "%02X".format(it.code) }.joinToString("")
        talk(module(0x7E0, 0x7E8, mapOf("0902" to "490201$hex"), functional = true)) { d, _ ->
            val id = d.identify()
            assertEquals(vin, id.vin)
            assertTrue(!d.uds)
        }
    }

    @Test
    fun aCarWithNobodyAt7E0IsNotWaitedFor() = talk(module(0x6A8, 0x688, emptyMap())) { d, fake ->
        d.answerIds = mapOf(0x6A8 to setOf(0x688))
        assertTrue(!d.identify().known)
        val asked = fake.heard.filter { it.startsWith("7E0 1A") || it.startsWith("7E0 22") }.distinct()
        assertEquals(listOf("7E0 1A90", "7E0 1A92", "7E0 22F190"), asked)
        assertTrue(d.isThere(0x6A8))
    }

    @Test
    fun nothingThatWritesLeaves() = talk(module(0x7E0, 0x7E8, emptyMap())) { d, fake ->
        for (service in listOf(0x04, 0x10, 0x11, 0x14, 0x27, 0x28, 0x2E, 0x2F, 0x30, 0x31, 0x34, 0x36, 0x3B, 0x85)) {
            val asked = runCatching { d.request(0x7E0, byteArrayOf(service.toByte(), 0x01), timeoutMs = 100) }
            assertTrue("request %02X".format(service), asked.isFailure)
            val raw = runCatching {
                d.raw(0x7E0, byteArrayOf(2, service.toByte(), 1), { true }, { null }, 20, 100)
            }
            assertTrue("raw %02X".format(service), raw.isFailure)
        }
        assertEquals(emptyList<String>(), fake.heard.toList())
    }
}
