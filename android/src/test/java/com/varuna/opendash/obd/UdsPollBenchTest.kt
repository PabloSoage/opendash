package com.varuna.opendash.obd

import com.varuna.opendash.data.Catalogue
import com.varuna.opendash.data.DidPoll
import com.varuna.opendash.data.Monitor
import com.varuna.opendash.protocol.Sm3Client
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Scan from nothing and poll a group, against an SM3 on the network — the
 * emulated one in front of the Cayenne's EDC17, or the car.
 *
 * Skipped unless `OPENDASH_SM3=host:port` and `OPENDASH_CATALOGUE=<plugin dir>`
 * are set. It does what the live screen does when Scan is pressed with no
 * module chosen: identify, take the model from the VIN and the engine's own
 * name (F19E), sweep that model's module addresses, ask the engine which of
 * its variant's identifiers it has, eight to a request — and then polls
 * `OPENDASH_PRESET` (default "Cayenne autopista") for `OPENDASH_SECONDS`
 * (default 30) the way Monitor does: mode 01 six PIDs a request, data
 * identifiers eight to a `22`, one batch a lap. With `OPENDASH_COMPARE=1` it
 * then polls the same rows one request each, the way it was done before, for
 * the same time.
 */
class UdsPollBenchTest {

    @Test
    fun scansFromNothingAndPollsAGroup() {
        val target = System.getenv("OPENDASH_SM3")
        val dir = System.getenv("OPENDASH_CATALOGUE")
        assumeTrue("OPENDASH_SM3 and OPENDASH_CATALOGUE not set", target != null && dir != null)
        val (host, port) = target!!.split(':').let { it[0] to it[1].toInt() }
        val c = Catalogue.load(File(dir!!))!!

        val sm3 = Sm3Client(host, port)
        sm3.connect()
        sm3.openChannel()
        try {
            val d = Diagnostics(sm3)
            val id = d.identify()
            assertTrue("engine did not identify over UDS", id.uds)

            // ── the model, the modules, the variant ────────────────────────
            val byVin = c.modelsForVin(id.vin)
            val byEngine = c.models.filter { c.locate(id.odx, Diagnostics.ENGINE, it) != null }
            val model = byVin.firstOrNull { it in byEngine } ?: byVin.singleOrNull() ?: byEngine.singleOrNull() ?: ""
            println("models by VIN type code: $byVin; by the engine's F19E: $byEngine -> '$model'")
            val addresses = c.namedModules.filter { c.modelOf(it) == model }
                .flatMap { c.addressesByModule[it].orEmpty() }
                .filter { it in 0x700..0x7E7 }.distinct().sorted()
            var t0 = System.currentTimeMillis()
            val answering = addresses.filter { a ->
                (if (a == Diagnostics.ENGINE) id.odx else d.readDataByIdentifier(0xF19E, a, timeoutMs = 250)?.let { Identifiers.text(it) }) != null
            }
            println("module sweep: ${answering.size} of ${addresses.size} addresses answered in " +
                "${(System.currentTimeMillis() - t0) / 1000.0} s: ${answering.joinToString { String.format("0x%03X", it) }}")
            val (module, variant) = c.locate(id.odx, Diagnostics.ENGINE, model)!!
            println("engine: $module / $variant")

            // ── what the engine has ────────────────────────────────────────
            val pool = c.parametersFor(module, variant).filter { it.pid in 0..0xffff }
            val ids = pool.map { it.pid }.distinct()
            t0 = System.currentTimeMillis()
            val answered = d.probe(ids, Diagnostics.ENGINE, widths = c.widthsOf(pool))
            println("probe, eight to a request: ${answered.size} of ${ids.size} in ${(System.currentTimeMillis() - t0) / 1000.0} s")
            val supported = d.supportedPids()
            println("standard PIDs: ${supported.sorted().joinToString(" ") { String.format("%02X", it) }}")

            // ── the group ──────────────────────────────────────────────────
            val presetName = System.getenv("OPENDASH_PRESET") ?: "Cayenne autopista"
            val keys = presetKeys(File(dir, "profiles.txt").readText(), presetName)
            assertTrue("no group '$presetName' in profiles.txt", keys.isNotEmpty())
            val rows = c.keptTo(pool, answered.keys).filter { answered[it.pid] == it.bytes }
            val byKey = rows.associateBy { it.rowKey }
            val pids = Pids.standard.associateBy { it.key }
            val targets = keys.mapNotNull { k ->
                pids[k]?.takeIf { it.id in supported }?.let { p ->
                    Monitor.Target(p.key, p.name, p.unit, p.identifier, batchPid = p.id, decode = { p.value(it) }) {
                        d.mode01(p.id)?.let { p.value(it) }
                    }
                } ?: byKey[k]?.let { p ->
                    val decode: (ByteArray) -> Double? = { raw ->
                        if (raw.size < p.bytes) null else {
                            var v = 0L
                            for (i in 0 until p.bytes) v = (v shl 8) or (raw[i].toLong() and 0xff)
                            p.scale(v)
                        }
                    }
                    Monitor.Target(p.rowKey, p.name, p.unit, p.identifierText, decode = decode, did = p.pid) {
                        d.readDataByIdentifier(p.pid)?.let(decode)
                    }
                }
            }
            val missing = keys.size - targets.size
            println("group '$presetName': ${targets.size} of ${keys.size} rows on this car" +
                (if (missing > 0) " (missing: ${keys.filter { k -> targets.none { it.key == k } }})" else ""))

            val seconds = (System.getenv("OPENDASH_SECONDS") ?: "30").toLong()
            report("batched", targets, pollBatched(d, targets, seconds * 1000))
            if (System.getenv("OPENDASH_COMPARE") == "1") {
                report("one at a time", targets, pollSingly(targets, seconds * 1000))
            }
        } finally {
            sm3.close()
        }
    }

    private class Tally(val ms: Long, val counts: Map<String, Int>, val last: Map<String, Double>)

    private fun pollBatched(d: Diagnostics, targets: List<Monitor.Target>, ms: Long): Tally {
        val counts = HashMap<String, Int>()
        val last = HashMap<String, Double>()
        // The longest the whole recording went without a value, which is what
        // the car's recordings of 17 December showed going wrong: 1.6 s and
        // 5.3 s holes whenever an answer needed more than one frame.
        var lastValue = System.currentTimeMillis()
        var longest = 0L
        var holes = 0
        val record: (Monitor.Target, Double?) -> Unit = { t, v ->
            if (v != null) {
                counts.merge(t.key, 1, Int::plus); last[t.key] = v
                val now = System.currentTimeMillis()
                if (now - lastValue > 1500) holes++
                longest = maxOf(longest, now - lastValue)
                lastValue = now
            }
        }
        val batched = targets.filter { it.batchPid != null }
        val byDid = targets.filter { it.did != null }
        val poll = DidPoll { d }
        val start = System.currentTimeMillis()
        var lap = 0
        val trace = System.getenv("OPENDASH_TRACE")?.toIntOrNull() ?: 0
        while (System.currentTimeMillis() - start < ms) {
            lap++
            for (chunk in batched.map { it.batchPid!! }.distinct().chunked(Monitor.MODE01_BATCH)) {
                val t0 = System.currentTimeMillis()
                val answers = d.mode01Batch(chunk)
                if (lap <= trace) {
                    println("  lap $lap mode01 ${chunk.joinToString(" ") { String.format("%02X", it) }}: " +
                        "${answers.keys.joinToString(" ") { String.format("%02X", it) }} in ${System.currentTimeMillis() - t0} ms")
                }
                for (t in batched) if (t.batchPid in chunk) record(t, answers[t.batchPid]?.let { t.decode!!(it) })
            }
            val t0 = System.currentTimeMillis()
            if (byDid.isNotEmpty()) poll.lap(byDid, { true }, record)
            if (lap <= trace) println("  lap $lap 22: ${System.currentTimeMillis() - t0} ms, ${poll.measured} widths known")
        }
        println("silences: longest $longest ms, $holes over 1.5 s; answers stalled ${counter(d, "getStalls")}, requests sent again ${counter(d, "getResent")}")
        return Tally(System.currentTimeMillis() - start, counts, last)
    }

    /** A counter of [Diagnostics], or "-" on a build that does not keep it. */
    private fun counter(d: Diagnostics, getter: String): String =
        runCatching { d.javaClass.getMethod(getter).invoke(d).toString() }.getOrDefault("-")

    private fun pollSingly(targets: List<Monitor.Target>, ms: Long): Tally {
        val counts = HashMap<String, Int>()
        val last = HashMap<String, Double>()
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < ms) {
            for (t in targets) {
                val v = t.request() ?: continue
                counts.merge(t.key, 1, Int::plus)
                last[t.key] = v
            }
        }
        return Tally(System.currentTimeMillis() - start, counts, last)
    }

    private fun report(label: String, targets: List<Monitor.Target>, t: Tally) {
        val s = t.ms / 1000.0
        val total = t.counts.values.sum()
        println(String.format(Locale.ROOT, "── %s: %d values in %.1f s, %.1f a second across %d rows", label, total, s, total / s, targets.size))
        for (x in targets) {
            val n = t.counts[x.key] ?: 0
            println(String.format(Locale.ROOT, "  %-10s %-58s %6.2f Hz  %12s %s", x.identifier, x.name.take(58), n / s,
                t.last[x.key]?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "-", x.unit))
        }
    }

    private fun presetKeys(text: String, name: String): List<String> {
        for (block in text.split("opendash-preset 1").drop(1)) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            if (lines.any { it == "name\t$name" }) {
                return lines.filter { !it.startsWith("module\t") && !it.startsWith("name\t") && !it.startsWith("every\t") }
            }
        }
        return emptyList()
    }
}
