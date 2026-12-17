package com.varuna.opendash.data

import com.varuna.opendash.obd.Diagnostics

/**
 * Polling UDS data identifiers eight to a request.
 *
 * A UDS engine has no packets to declare: the Cayenne's EDC17 refuses `2C`
 * and `2A` (`7F 2C 11`, `7F 2A 11`) and `23` (`7F 23 7F`), so everything is
 * asked. What it does take is up to eight identifiers in one `22` (see
 * [Diagnostics.readDataByIdentifiers]), which saves every round trip but the
 * first of each eight.
 *
 * Splitting that answer needs each identifier's width, and the catalogue's
 * word is not enough — this engine answers 0x0105 in two bytes where PIWIS
 * says one. So an identifier is first asked alone, which measures its width,
 * and only then joins a batch. A batch whose answer will not split is
 * forgotten and its identifiers measured again.
 *
 * One batch a lap, in turn. A lap also carries every mode 01 batch, and a
 * mode 01 request costs the module one task cycle for six PIDs where eight
 * identifiers cost it about eight, so taking all the batches every lap would
 * slow the fast lane to the pace of the slow one.
 */
class DidPoll(private val diagnostics: () -> Diagnostics = { com.varuna.opendash.Session.diagnostics }) {

    /** Width each identifier answered with, by module and identifier. */
    private val widths = HashMap<Long, Int>()
    private var turn = 0

    private fun key(module: Int, did: Int) = (module.toLong() shl 16) or did.toLong()

    /** How many identifiers have a known width, for a test to see. */
    val measured: Int get() = widths.size

    fun lap(
        targets: List<Monitor.Target>,
        running: () -> Boolean,
        record: (Monitor.Target, Double?) -> Unit,
    ) {
        val d = diagnostics()
        val all = HashMap<Long, MutableList<Monitor.Target>>()
        for (t in targets) all.getOrPut(key(t.module, t.did!!)) { ArrayList() }.add(t)
        val modules = targets.map { it.module }.distinct()
        val batches = ArrayList<Pair<Int, List<Int>>>()
        for (module in modules) {
            val dids = targets.filter { it.module == module }.map { it.did!! }.distinct()
            // Not yet measured: alone, which is what measures it.
            for (did in dids.filter { key(module, it) !in widths }) {
                if (!running()) return
                val raw = try {
                    d.readDataByIdentifier(did, txId = module)
                } catch (_: Exception) {
                    null
                }
                if (raw != null) widths[key(module, did)] = raw.size
                for (t in all[key(module, did)].orEmpty()) record(t, raw?.let { t.decode!!(it) })
            }
            dids.filter { key(module, it) in widths }
                .chunked(Diagnostics.MAX_DIDS)
                .forEach { batches.add(module to it) }
        }
        if (batches.isEmpty() || !running()) return
        val (module, chunk) = batches[turn++ % batches.size]
        val got = try {
            d.readDataByIdentifiers(
                chunk,
                txId = module,
                widths = chunk.associateWith { listOf(widths.getValue(key(module, it))) },
            )
        } catch (_: Exception) {
            null
        }
        if (got == null) {
            // Refused or unsplittable: measure them again, one at a time.
            for (did in chunk) widths.remove(key(module, did))
        }
        for (did in chunk) {
            val raw = got?.get(did)
            for (t in all[key(module, did)].orEmpty()) record(t, raw?.let { t.decode!!(it) })
        }
    }
}
