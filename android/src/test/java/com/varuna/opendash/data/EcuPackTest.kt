package com.varuna.opendash.data

import com.varuna.opendash.obd.Fault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

class EcuPackTest {

    @get:Rule
    val dir = TemporaryFolder()

    private fun gz(text: String): ByteArray =
        ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(text.toByteArray()) } }.toByteArray()

    private fun value(name: String, request: String, at: Int) = "L\t$name\t$request\t$at\t1\tb\t0\t8\t0\t1\t0\t\t0\t0\t\n"

    private fun catalogue(): Catalogue {
        val petrol = gz(value("Rpm", "2101", 4) + value("Knock", "2102", 9))
        val diesel = gz(value("Rpm", "2101", 4) + value("Rail", "2103", 5))
        val faults = gz("D\tP000600\tFuel shut-off valve\nD\tP0101\tAir mass\n")
        File(dir.root, "ecus.pack").writeBytes(petrol + diesel + faults)
        val f = petrol.size + diesel.size
        File(dir.root, "ecus.tsv.gz").writeBytes(
            gz(
                "head\n" +
                    "a\tEngine\t7E0\t7E8\t0\t${petrol.size}\t$f\t${faults.size}\t2\t2\n" +
                    "b\tEngine\t7E0\t7E8\t${petrol.size}\t${diesel.size}\t$f\t${faults.size}\t2\t2\n",
            ),
        )
        File(dir.root, "fitted.tsv.gz").writeBytes(
            gz("head\ni30\tEngine\t2017 [a]\ta\ni30\tEngine\t2018 [b]\tb\n"),
        )
        File(dir.root, "parameters.tsv").writeText("key\tname\tpid\tbytes\tformula\tunit\tmin\tmax\n")
        File(dir.root, "plugin.json").writeText("""{ "protocol": "uds" }""")
        return Catalogue.load(dir.root)!!
    }

    @Test
    fun aModuleIsItsVariantsTogetherOrOneOfThem() {
        val c = catalogue()
        assertEquals(listOf("i30"), c.models)
        assertEquals(listOf("i30: Engine"), c.namedModules)
        assertEquals(listOf("Rpm", "Knock", "Rail"), c.parametersFor("i30: Engine").map { it.name })
        assertEquals(listOf("Rpm", "Rail"), c.parametersFor("i30: Engine", "2018 [b]").map { it.name })
        assertEquals(mapOf(0x7E0 to setOf(0x7E8)), c.answerIds)
    }

    @Test
    fun whatItAnswersSaysWhichItIs() {
        val c = catalogue()
        val all = c.variantsOf("i30: Engine")
        fun id(name: String) = c.parametersFor("i30: Engine").first { it.name == name }.pid
        assertEquals("2018 [b]", c.bestFit(all, mapOf(id("Rpm") to 20, id("Rail") to 20))?.name)
        // An answer too short for its values is somebody else's.
        assertEquals("2017 [a]", c.bestFit(all, mapOf(id("Rpm") to 20, id("Rail") to 2, id("Knock") to 20))?.name)
        assertNull(c.bestFit(all, emptyMap()))
    }

    @Test
    fun localIdentifiersAreNotTakenForPids() {
        assertTrue(catalogue().parametersFor("i30: Engine").all { it.pid > 0xffff && it.requestable })
    }

    @Test
    fun faultsAreNamedWithAndWithoutTheirType() {
        val c = catalogue()
        val typed = Fault(0x000600, true, Fault.Kind.CURRENT)
        val plain = Fault(0x010100, false, Fault.Kind.STORED)
        val m = FaultTexts.find(c.pack!!, c.pack!!.ecus.values.toList(), listOf(typed, plain))
        assertEquals("Fuel shut-off valve", m[typed.hex]?.text)
        assertEquals("Air mass", m[plain.hex]?.text)
    }

    @Test
    fun aRawNumberMeansWhatItsModuleSaysOrWhatAllAgreeOn() {
        File(dir.root, FaultTexts.FILE).writeBytes(
            gz(
                "module\tcode\traw\ttext_en\ttext_es\ttext_de\n" +
                    "Start\tB114811\t106207\tTerminal 15\tBorne 15\t\n" +
                    "Radio\tB200000\t106207\tSpeaker\t\t\n" +
                    "Radio\tB200100\t000001\tAntenna\t\t\n",
            ),
        )
        val f = Fault(0x106207, true, Fault.Kind.CURRENT)
        val g = Fault(0x000001, true, Fault.Kind.CURRENT)
        val m = FaultTexts.find(dir.root, listOf(f, g), setOf("Start"), "es")
        assertEquals("B114811" to "Borne 15", m[f.hex]!!.let { it.code to it.text })
        assertEquals("Antenna", m[g.hex]?.text)
        assertNull(FaultTexts.find(dir.root, listOf(f), setOf("Other"), "en")[f.hex])
    }

    @Test
    fun theFormulasOfLaterGmPackages() {
        fun p(formula: String, min: Double = 0.0) = Catalogue.Parameter("k", "n", 1, 2, formula, "", min, 0.0)
        assertEquals(10.0, p("y=(0.5x+-40)/1").scale(100)!!, 1e-9)
        assertEquals(2.0, p("X(0)/64").scale(128)!!, 1e-9)
        assertEquals(7.0, p("X(0)").scale(7)!!, 1e-9)
        val states = p("([0,0],Malfunction),([1,2],Not Run),([3,3],Okay)")
        assertEquals("Not Run", states.stateOf(states.scale(2)!!))
        assertEquals("Okay", states.stateOf(3.0))
        assertNull(states.stateOf(9.0))
        assertNull(p("BSCII").scale(1))
        // As before: signed only without an offset, and a minimum below zero.
        assertEquals(-0.052, p("(X(0)*0.002)+0", -0.256).scale(0xffff - 25)!!, 1e-9)
        assertEquals(1.0, p("(X(0)>>3)&0x1").scale(8)!!, 1e-9)
    }

    /** The real packs, when a checkout of them is at hand. */
    @Test
    fun theRealPacksOpen() {
        val root = System.getenv("OPENDASH_PLUGINS")
        assumeTrue("OPENDASH_PLUGINS not set", root != null)
        for (brand in listOf(
            "hyundai-scanmatik", "kia-scanmatik", "mitsubishi-mut3se", "psa-diagbox",
            "mitsubishi-scanmatik", "gm-daewoo-scanmatik", "chinese-scanmatik", "russian-scanmatik",
        )) {
            val t0 = System.currentTimeMillis()
            val c = Catalogue.load(File(root!!, brand))!!
            val t1 = System.currentTimeMillis()
            val biggest = c.namedModules.take(400).maxBy { c.parametersFor(it).size }
            val blocks = c.pack!!.ecus.values.distinctBy { it.valuesAt to it.valuesLength }
            var rows = 0
            for (e in blocks) {
                val v = c.pack!!.valuesOf(e)
                assertEquals("$brand ${e.id}", e.values, v.size)
                assertEquals("$brand ${e.id} keys", v.size, v.map { it.rowKey }.toSet().size)
                rows += v.size
            }
            println(
                "$brand: ${c.models.size} models, ${c.namedModules.size} modules, ${c.variants.size} variants, " +
                    "$rows values in ${blocks.size} blocks, open in ${t1 - t0} ms, " +
                    "largest of 400 modules: $biggest ${c.parametersFor(biggest).size}",
            )
        }
    }

    /** The groups for any engine name rows by the key the app gives them, so most engines have enough. */
    @Test
    fun theGroupsForAnyEngineFitTheEngines() {
        val root = System.getenv("OPENDASH_PLUGINS")
        assumeTrue("OPENDASH_PLUGINS not set", root != null)
        for (brand in listOf("hyundai-scanmatik", "kia-scanmatik")) {
            val groups = Presets.read(File(File(root!!, brand), "profiles.txt").readText())
            assertEquals(2, groups.size)
            assertTrue(groups.all { it.module == Presets.ANY })
            val c = Catalogue.load(File(root, brand))!!
            val engines = c.namedModules.filter { m ->
                listOf("Engine", "Leaded", "Unleaded").any { c.shortName(m).startsWith(it) } &&
                    c.addressesByModule[m].orEmpty().any { it == 0x7E0 || it == 0x7E7 }
            }
            var fit = 0
            for (m in engines) {
                val letter = m.substringAfterLast(" · ").take(1)
                val group = groups.first { it.name.startsWith(if (letter == "D") "Diesel" else "Petrol") }
                val rows = c.parametersFor(m, c.variantsOf(m).first().name).mapTo(HashSet()) { it.rowKey }
                if (group.keys.count { it in rows } >= Presets.ENOUGH) fit++
            }
            println("$brand groups: $fit of ${engines.size} engine modules")
            assertTrue(fit >= 0.9 * engines.size)
        }
    }
}
