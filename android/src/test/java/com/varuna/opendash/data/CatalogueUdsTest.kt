package com.varuna.opendash.data

import com.varuna.opendash.obd.Identifiers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * What a UDS catalogue needs that a GM one does not: knowing it is UDS, and
 * finding the variant a module names over `22 F19E`.
 *
 * The strings are the ones the Cayenne's own engine software answered in the
 * emulator, and the variant names are PIWIS's.
 */
class CatalogueUdsTest {

    @get:Rule
    val dir = TemporaryFolder()

    private fun write(name: String, text: String) =
        java.io.File(dir.root, name).writeText(text.trimIndent() + "\n")

    private fun catalogue(protocol: String?): Catalogue {
        write(
            "parameters.tsv",
            """
            key	name	pid	bytes	formula	unit	min	max
            000C_aaaa	Something at DID 0x000C	12	2	(X(0)*1)+0		0	65535
            1057_bbbb	P020_Boost pressure actual value	4183	2	(X(0)*1)+0	hPa	0	65535
            """,
        )
        val module = "Cayenne (92A): DME V6 Diesel from model year 2012 (C)"
        write(
            "variants.tsv",
            """
            variant	module	key
            E2/EV_ECM30TDI0117P5907401K_001	$module	000C_aaaa
            E2/EV_ECM30TDI0117P5907401L_001	$module	1057_bbbb
            E2/EV_ECM30TDI0117P5907401_001	$module	000C_aaaa
            """,
        )
        write("modules.tsv", "name\taddress\tbus\tvariant\n$module\t2016\tHS_CAN_500k\tE2/BV_ECM30_GEN2_TNF")
        if (protocol != null) write("plugin.json", """{ "id": "x", "protocol": "$protocol" }""")
        return Catalogue.load(dir.root)!!
    }

    @Test
    fun protocolComesFromThePluginManifest() {
        assertTrue(catalogue("uds").uds)
    }

    @Test
    fun noManifestMeansTheOldBehaviour() {
        assertFalse(catalogue(null).uds)
    }

    @Test
    fun variantIsFoundByTheNameTheModuleGives() {
        val c = catalogue("uds")
        val module = c.namedModules.single()
        assertEquals(
            "E2/EV_ECM30TDI0117P5907401L_001",
            c.variantForOdx(module, "EV_ECM30TDI0117P5907401L"),
        )
        // The bare part number must not be taken for a longer one that starts with it.
        assertEquals(
            "E2/EV_ECM30TDI0117P5907401_001",
            c.variantForOdx(module, "EV_ECM30TDI0117P5907401"),
        )
        assertNull(c.variantForOdx(module, "EV_ECM20TDI"))
        assertNull(c.variantForOdx(module, null))
    }

    @Test
    fun udsTextLosesItsPadding() {
        val answer = "7P5907401L ".toByteArray() + byteArrayOf(0, 0, 0xff.toByte())
        assertEquals("7P5907401L", Identifiers.text(answer))
        assertNull(Identifiers.text(byteArrayOf(0x01, 0x02)))
        assertNull(Identifiers.text(byteArrayOf(0, 0)))
    }
}
