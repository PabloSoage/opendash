package com.varuna.opendash.obd

import com.varuna.opendash.data.Catalogue
import com.varuna.opendash.protocol.Sm3Client
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The UDS path end to end, against an SM3 on the network: a real one at the
 * car, or the emulated one `tc179x sm3` puts in front of an emulated EDC17.
 *
 * Skipped unless `OPENDASH_SM3=host:port` and `OPENDASH_CATALOGUE=<plugin dir>`
 * are set, because it needs both a bus and a catalogue that only exist on the
 * bench. It runs the same code the app runs — [Diagnostics.identify],
 * [Catalogue.variantForOdx], [Diagnostics.probe] and a read of what answered —
 * and, with `OPENDASH_OUT=<file>`, writes what it found as a known-vehicles
 * record, the format a catalogue publishes in `vehicles.txt`.
 *
 * `OPENDASH_MODULE` names the catalogue module (default: the first one at
 * 0x7E0 whose name contains `OPENDASH_MODULE_HINT`, default "V6 Diesel").
 */
class UdsBenchTest {

    @Test
    fun identifiesProfilesAndReadsAnEngine() {
        val target = System.getenv("OPENDASH_SM3")
        val dir = System.getenv("OPENDASH_CATALOGUE")
        assumeTrue("OPENDASH_SM3 and OPENDASH_CATALOGUE not set", target != null && dir != null)
        val (host, port) = target!!.split(':').let { it[0] to it[1].toInt() }

        val catalogue = Catalogue.load(File(dir!!))
        assertTrue("catalogue did not load", catalogue != null)
        val c = catalogue!!
        assertTrue("plugin.json does not declare protocol uds", c.uds)

        val sm3 = Sm3Client(host, port)
        sm3.connect()
        sm3.openChannel()
        try {
            val d = Diagnostics(sm3)
            val id = d.identify()
            println("identify: uds=${id.uds} vin=${id.vin?.let { mask(it) }} engine=${id.engine} " +
                "odx=${id.odx} calibration=${id.calibration} serial=${id.moduleSerial}")
            assertTrue("engine did not identify over UDS", id.uds)

            val block = d.identification(Diagnostics.ENGINE)
            println("identification block: ${block.size} identifiers")
            for (row in block) {
                val text = Identifiers.text(row.bytes)?.let { if (row.id == 0xF190) mask(it) else it }
                println(String.format("  %04X  %-45s %s", row.id, row.label, text ?: row.hex))
            }

            val hint = System.getenv("OPENDASH_MODULE_HINT") ?: "V6 Diesel"
            val module = System.getenv("OPENDASH_MODULE")
                ?: c.namedModules.firstOrNull { name ->
                    Diagnostics.ENGINE in c.addressesByModule[name].orEmpty() &&
                        c.variantForOdx(name, id.odx) != null
                }
                ?: c.namedModules.first { name ->
                    Diagnostics.ENGINE in c.addressesByModule[name].orEmpty() && name.contains(hint)
                }
            val variant = c.variantForOdx(module, id.odx).orEmpty()
            println("module: $module")
            println("variant from F19E: ${variant.ifEmpty { "(none: all variants of the module)" }}")

            val pool = c.parametersFor(module, variant)
            val ids = pool.map { it.pid }.filter { it in 0..0xffff }.distinct()
            val started = System.currentTimeMillis()
            val answered = d.probe(ids, Diagnostics.ENGINE, onProgress = { i, n ->
                if (i % 100 == 0) println("  probe $i/$n")
            }, widths = c.widthsOf(pool))
            val took = System.currentTimeMillis() - started
            println("probe: ${answered.size} of ${ids.size} identifiers answered in ${took / 1000.0} s")
            assertTrue("nothing answered", answered.isNotEmpty())

            // Read every row that fits the width the module answered with.
            val rows = c.keptTo(pool, answered.keys)
                .filter { p -> answered[p.pid] == p.bytes }
                .filter { it.bytes in 1..4 }
            println("rows kept to the car: ${rows.size} of ${pool.size}")
            var read = 0
            for (p in rows.sortedBy { it.pid }) {
                val raw = d.readDataByIdentifier(p.pid, Diagnostics.ENGINE) ?: continue
                if (raw.size < p.bytes) continue
                var v = 0L
                for (i in 0 until p.bytes) v = (v shl 8) or (raw[i].toLong() and 0xff)
                val value = p.scale(v)
                read++
                println(String.format("  %s  %-60s %12s %s", p.identifierText, p.name.take(60),
                    value?.let { String.format("%.3f", it) } ?: "raw $v", p.unit))
            }
            println("values read: $read")

            System.getenv("OPENDASH_OUT")?.let { out ->
                val label = System.getenv("OPENDASH_LABEL") ?: "UDS engine"
                val text = buildString {
                    append("vehicle\t").append(label).append('\n')
                    append("module\t").append(Diagnostics.ENGINE).append('\n')
                    append("taken\t").append(System.currentTimeMillis()).append('\n')
                    append("supported\t\n")
                    append("asked\t").append(ids.joinToString(",")).append('\n')
                    append("answered\t")
                    append(answered.entries.joinToString(",") { it.key.toString() + ":" + it.value })
                    append('\n')
                }
                File(out).writeText(text)
                println("record written to $out")
            }
        } finally {
            sm3.close()
        }
    }

    /** The VIN is not printed whole: a log is something that gets shared. */
    private fun mask(vin: String): String =
        if (vin.length <= 6) vin else vin.take(3) + "…" + vin.takeLast(3)
}
