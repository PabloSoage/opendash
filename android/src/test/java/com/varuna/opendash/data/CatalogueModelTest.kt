package com.varuna.opendash.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Finding the module and variant on a catalogue that names models, as PIWIS
 * does: one ODX name belongs to the Cayenne 92A and to the Panamera 970, and
 * the VIN's type code tells them apart.
 */
class CatalogueModelTest {

    @get:Rule
    val dir = TemporaryFolder()

    private fun write(name: String, text: String) =
        java.io.File(dir.root, name).writeText(text.trimIndent() + "\n")

    private val cayenne = "Cayenne (92A): DME V6 Diesel from model year 2012 (C)"
    private val panamera = "Panamera (970): DME V6 Diesel"
    private val climate = "Cayenne (92A): A/C"

    private fun catalogue(): Catalogue {
        write(
            "parameters.tsv",
            """
            key	name	pid	bytes	formula	unit	min	max
            1057_bbbb	P020_Boost pressure actual value	4183	2	(X(0)*1)+0	hPa	0	65535
            0105_cccc	Test routine	261	1	(X(0)*1)+0		0	255
            0105_dddd	Test routine wide	261	2	(X(0)*1)+0		0	65535
            """,
        )
        write(
            "variants.tsv",
            """
            variant	module	key
            E2/EV_ECM30TDI0117P5907401L_001	$cayenne	1057_bbbb
            G1/EV_ECM30TDI0117P5907401L_001	$panamera	1057_bbbb
            9x1/BKE_1_Zone	$climate	0105_cccc
            9x1/BKE_1_Zone	$climate	0105_dddd
            """,
        )
        write(
            "modules.tsv",
            "name\taddress\tbus\tvariant\n" +
                "$cayenne\t2016\tHS\tx\n$panamera\t2016\tHS\tx\n$climate\t1862\tHS\tx",
        )
        write("plugin.json", """{ "protocol": "uds" }""")
        return Catalogue.load(dir.root)!!
    }

    @Test
    fun modelsComeFromTheModuleNames() {
        val c = catalogue()
        assertEquals(listOf("Cayenne (92A)", "Panamera (970)"), c.models)
        assertEquals("A/C", c.shortName(climate))
    }

    @Test
    fun theVinTypeCodePicksTheModel() {
        val c = catalogue()
        assertEquals(listOf("Cayenne (92A)"), c.modelsForVin("WP1ZZZ92ZBLA00000"))
        assertEquals(listOf("Panamera (970)"), c.modelsForVin("WP0ZZZ97ZBL000000"))
        assertEquals(emptyList<String>(), c.modelsForVin(null))
    }

    @Test
    fun locateKeepsToTheModel() {
        val c = catalogue()
        val odx = "EV_ECM30TDI0117P5907401L"
        assertEquals(cayenne to "E2/EV_ECM30TDI0117P5907401L_001", c.locate(odx, 0x7E0, "Cayenne (92A)"))
        assertEquals(panamera to "G1/EV_ECM30TDI0117P5907401L_001", c.locate(odx, 0x7E0, "Panamera (970)"))
        assertNull(c.locate(odx, 0x746, "Cayenne (92A)"))
    }

    @Test
    fun widthsListEveryWidthOfAnIdentifier() {
        val c = catalogue()
        assertEquals(setOf(1, 2), c.widthsOf(c.parameters)[261])
    }
}
