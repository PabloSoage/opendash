package com.varuna.opendash.obd

import com.varuna.opendash.data.Catalogue
import com.varuna.opendash.data.Fitting
import com.varuna.opendash.protocol.FakeSm3
import com.varuna.opendash.protocol.Frame
import com.varuna.opendash.protocol.KLine
import com.varuna.opendash.protocol.Sm3Client
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * K-line modules: the messages against the ones captured from the
 * manufacturer's software, and the conversation against a simulated adapter.
 * The adapter's answers are as its library reads them; none is from a car.
 */
class KLineTest {

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun data(message: ByteArray) = Frame.decode(message)!!.first.data

    private fun <T> talk(
        kline: List<FakeSm3.KModule>,
        can: List<FakeSm3.Module> = emptyList(),
        block: (Diagnostics, FakeSm3, Sm3Client) -> T,
    ): T = FakeSm3(modules = can, kline = kline).use { fake ->
        val sm3 = Sm3Client("127.0.0.1", fake.port)
        sm3.connect()
        sm3.openChannel()
        try {
            block(Diagnostics(sm3), fake, sm3)
        } finally {
            sm3.close()
        }
    }

    private fun answering(vararg replies: Pair<String, String>): (String) -> List<String> = { q ->
        (replies.toMap()[q] ?: ("7F" + q.take(2) + "11")).split(" ")
    }

    @Test
    fun theMessagesAreTheOnesCaptured() {
        // smwin looking for OBD on the K-line of pin 7, 25-b-obd2.log.
        assertArrayEquals(
            hex("00 01 2c01 1900 3200 e803 0700 6400 1400 6400 c0 33 f1 81"),
            data(KLine.fastInit(KLine.OBD, KLine.OBD_LINK, KLine.ANSWER_MS)),
        )
        assertArrayEquals(
            hex("00 00 33 08 01 2c01 f401 2c01 2c01 2300 3200 400d0300"),
            data(KLine.slowInit(KLine.OBD)),
        )
        // The same but for byte 1, how long an answer may be: 6 in the capture.
        val iso = data(KLine.iso9141(byteArrayOf(1, 0)))
        iso[1] = 6
        assertArrayEquals(hex("00 06 6400 0700 6400 1400 6400 68 6a f1 01 00"), iso)
        val block = ByteArray(305)
        for ((at, v) in mapOf(16 to 1, 17 to 0xa0, 18 to 0x28, 21 to 7, 22 to 7, 23 to 15, 24 to 3, 25 to 8, 27 to 1, 35 to 0xf1, 36 to 0x6b)) {
            block[at] = v.toByte()
        }
        assertArrayEquals(block, data(KLine.configure(KLine.OBD, KLine.OBD_LINK)))
    }

    @Test
    fun anAddressIsAPinAndAModule() {
        val a = KLine.address(12, 0x98)
        assertEquals("K12:98", KLine.text(a))
        assertEquals(12, KLine.pinOf(a))
        for (marker in listOf(Diagnostics.ANY, Diagnostics.LISTED, Diagnostics.PAIRED, 0x7E0, 0x7DF)) {
            assertFalse(KLine.isKLine(marker))
        }
        val block = data(KLine.configure(a, KLine.Link()))
        assertEquals(listOf(12, 12, 0), block.slice(21..23).map { it.toInt() })
    }

    private val climate = KLine.address(12, 0x98)
    private val marked = 0x40000000 or 5 or (65 shl 4) or (0xF1 shl 16) or (3 shl 24)
    private val plain = 0x40000000 or 5 or (65 shl 4) or (0xF1 shl 16)

    @Test
    fun aModuleIsWokenOnceAndAskedMany() = talk(
        listOf(FakeSm3.KModule(12, 0x98, mark = 1, reply = answering("2101" to "6101AABBCC"))),
    ) { d, fake, _ ->
        d.answerIds = mapOf(climate to setOf(marked))
        assertTrue(d.isThere(climate))
        repeat(3) { assertArrayEquals(hex("6101AABBCC"), d.readWhole(hex("2101"), climate)) }
        assertEquals(1, fake.heard.count { it.endsWith(" 81") })
        assertFalse(d.isThere(KLine.address(8, 0x28)))
        assertFalse(d.isThere(KLine.address(12, 0x40)))
    }

    @Test
    fun bothKindsOfHeaderAreTried() = talk(
        listOf(FakeSm3.KModule(12, 0x98, mark = 0, reply = answering("2101" to "610101"))),
    ) { d, _, _ ->
        d.answerIds = mapOf(climate to setOf(marked, plain))
        assertNotNull(d.readWhole(hex("2101"), climate))
    }

    @Test
    fun waitBusyAndSomebodyElsesAnswer() {
        var asked = 0
        talk(
            listOf(
                FakeSm3.KModule(8, 0x28, reply = { q ->
                    when (q) {
                        "2101" -> listOf("7F2178", "7F2178", "610155")
                        "2102" -> if (asked++ < 2) listOf("7F2121") else listOf("610266")
                        else -> listOf("610177")
                    }
                }),
            ),
        ) { d, _, _ ->
            val abs = KLine.address(8, 0x28)
            assertArrayEquals(hex("610155"), d.readWhole(hex("2101"), abs))
            assertArrayEquals(hex("610266"), d.readWhole(hex("2102"), abs))
            assertNull(d.readWhole(hex("2103"), abs))
        }
    }

    @Test
    fun aModuleThatForgotIsWokenAgain() = talk(
        listOf(FakeSm3.KModule(12, 0x98, forgetsMs = 100, reply = answering("2101" to "610101"))),
    ) { d, fake, _ ->
        assertNotNull(d.readWhole(hex("2101"), climate))
        Thread.sleep(200)
        assertNotNull(d.readWhole(hex("2101"), climate))
        assertEquals(2, fake.heard.count { it.endsWith(" 81") })
    }

    @Test
    fun theChannelGoesToTheKLineAndBack() = talk(
        listOf(FakeSm3.KModule(12, 0x98, reply = answering("2101" to "610101"))),
        listOf(FakeSm3.Module(0x7E0, 0x7E8) { q -> listOf("62" + q.drop(2) + "0102030405060708") }),
    ) { d, fake, sm3 ->
        repeat(2) {
            assertNotNull(d.readDataByIdentifier(0x1057))
            assertFalse(sm3.onKLine)
            assertNotNull(d.readWhole(hex("2101"), climate))
            assertTrue(sm3.onKLine)
        }
        // A heartbeat meant for the engine does not take the channel away.
        d.whileStreaming(Diagnostics.ENGINE) {
            repeat(5) {
                Thread.sleep(600)
                assertNotNull(d.readWhole(hex("2101"), climate))
            }
        }
        assertTrue(fake.heard.toString(), fake.heard.none { it.startsWith("LOST") })
    }

    @Test
    fun faultsAreAskedAsTheCatalogueSays() = talk(
        listOf(
            FakeSm3.KModule(12, 0x98, reply = answering("18008000" to "58029012609013E0")),
            FakeSm3.KModule(12, 0x58, reply = answering("138000" to "530293460000")),
            FakeSm3.KModule(12, 0x40, reply = answering("18008000" to "5800")),
        ),
    ) { d, fake, _ ->
        d.faultRequests = mapOf(climate to listOf(hex("18008000")), KLine.address(12, 0x58) to listOf(hex("138000")))
        val a = d.moduleFaults(climate)
        assertEquals(ModuleFaults.Outcome.READ, a.outcome)
        assertEquals(listOf("B1012", "B1013"), a.faults.map { it.sae })
        assertEquals(listOf("B1346"), d.moduleFaults(KLine.address(12, 0x58)).faults.map { it.sae })
        // Nothing said for this one, and it does none of the general ones.
        assertEquals(ModuleFaults.Outcome.REFUSED, d.moduleFaults(KLine.address(12, 0x40)).outcome)
        assertEquals(ModuleFaults.Outcome.SILENT, d.moduleFaults(KLine.address(8, 0x28)).outcome)
        assertTrue(fake.heard.none { it.contains(" 14") })
    }

    @Test
    fun nothingThatWritesGoesOutOnAKLineEither() = talk(
        listOf(FakeSm3.KModule(12, 0x98, reply = { listOf("6E") })),
    ) { d, fake, _ ->
        for (service in listOf("14FF00", "2E0101", "3000", "310401", "3B9000", "2701", "1185")) {
            val refused = runCatching { d.request(climate, hex(service)) }.exceptionOrNull()
            assertTrue(service, refused is IllegalArgumentException)
        }
        assertTrue(fake.heard.isEmpty())
    }

    /** The three ways an old car does OBD. */
    @Test
    fun obdOfACarWithoutCan() {
        for (key in listOf(0, 0xE9, 0x08)) talk(
            listOf(
                FakeSm3.KModule(
                    7, 0x11, functional = true, slowKey = key,
                    reply = answering("0100" to "4100BE1FA810", "010C" to "410C0C80", "010D" to "410D00", "03" to "43010100000000"),
                ),
            ),
        ) { d, _, _ ->
            assertFalse(d.identify().known)
            assertTrue("key $key", d.obdOnKLine)
            assertEquals(setOf(0x0C, 0x0D), d.mode01Batch(listOf(0x0C, 0x0D)).keys)
            assertEquals(listOf("P0101"), d.obdFaults()!!.getValue(KLine.OBD).map { it.sae })
        }
    }

    @Test
    fun theKLineModulesOfTheRealCatalogues() {
        val root = System.getenv("OPENDASH_PLUGINS")
        assumeTrue("OPENDASH_PLUGINS not set", root != null)
        for (brand in listOf("hyundai-scanmatik", "kia-scanmatik")) {
            val c = Catalogue.load(File(root!!, brand))!!
            val ecus = c.pack!!.ecus.values.filter { KLine.isKLine(it.tx) }
            println("$brand: ${ecus.size} K-line definitions, ${ecus.sumOf { it.values }} values, at ${ecus.map { it.tx }.distinct().size} addresses")
            assertTrue(ecus.size > 200)
            for ((address, ways) in c.answerIds.filterKeys { KLine.isKLine(it) }) {
                assertTrue(KLine.text(address), KLine.pinOf(address) in 1..15 && KLine.links(ways).size in 1..3)
            }
            for (requests in c.faultRequests.values) for (r in requests) assertTrue(r[0].toInt() == 0x18 || r[0].toInt() == 0x13)
            for (e in ecus) for (p in c.pack!!.valuesOf(e)) assertTrue(p.packed!!.request[0].toInt() in listOf(0x21, 0x22))
        }
    }

    /** The car this was wanted for: engine on CAN, and the rest of it on K-lines. */
    @Test
    fun aSonataIsFoundWithItsKLineModules() {
        val root = System.getenv("OPENDASH_PLUGINS")
        assumeTrue("OPENDASH_PLUGINS not set", root != null)
        val c = Catalogue.load(File(root!!, "hyundai-scanmatik"))!!
        val model = c.models.first { it.startsWith("SONATA(NF)") }
        val pack = c.pack!!
        val car = c.namedModules.filter { c.modelOf(it) == model }.flatMap { c.variantsOf(it) }
            .groupBy { it.ecu!!.tx }.mapValues { (_, v) -> v.maxBy { it.size } }
        val sizes = car.mapValues { (_, v) ->
            pack.valuesOf(v.ecu!!).groupBy { it.packed!!.id }.mapValues { (_, l) -> l.maxOf { it.packed!!.at + it.packed!!.bytes - it.packed!!.header } }
        }
        val found = Fitting(c).find(model, Fitting.ENGINES, { it in car }, { p, a -> sizes.getValue(a)[p.id] })
        println(model + ": " + car.keys.sorted().joinToString { if (KLine.isKLine(it)) KLine.text(it) else "%03X".format(it) })
        println(found.modules.keys.sorted().joinToString("\n"))
        assertEquals(car.keys.sorted(), found.present)
        assertTrue(car.keys.any { KLine.isKLine(it) })
    }
}
