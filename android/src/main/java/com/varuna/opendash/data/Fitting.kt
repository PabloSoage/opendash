package com.varuna.opendash.data

import com.varuna.opendash.protocol.KLine

/**
 * Which modules of a model a car has, for a catalogue whose modules do not
 * name themselves (Hyundai, Kia, PSA, Mitsubishi).
 *
 * Each address of the model is asked for life, and the module there is asked
 * what the definitions listed at it would ask; the one whose questions are all
 * answered is taken. See [Catalogue.bestFits].
 *
 * Two things make an address hold more than one name:
 *
 *  - Hyundai and Kia list a module once per engine, `ABS/ESP · G 1.6 MPI`.
 *    Those are alternatives, and the engine found says which. It is at 7E0
 *    in most, and elsewhere in some: see [ENGINES].
 *  - They also put several systems behind one address: the body computer, the
 *    tyre monitor and the key learning of an Elantra all answer at 7A0. Those
 *    are all there at once, so each system is looked for on its own.
 */
class Fitting(private val catalogue: Catalogue) {

    class Found(
        /** The addresses where somebody answered. */
        val present: List<Int>,
        /** Module to its variant; an empty variant is "this module, any of them". */
        val modules: Map<String, String>,
    )

    fun find(
        model: String,
        engineAddresses: List<Int>,
        isThere: (Int) -> Boolean,
        ask: (Packed, Int) -> Int?,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): Found {
        val pack = catalogue.pack ?: return Found(emptyList(), emptyMap())
        val byAddress = catalogue.namedModules.filter { catalogue.modelOf(it) == model }
            .flatMap { catalogue.variantsOf(it) }
            .filter { it.ecu != null }
            .groupBy { it.ecu!!.tx }
        val engineAddress = engineAddresses.firstOrNull { it in byAddress && isThere(it) } ?: engineAddresses.first()
        // The engine first: what it is narrows everything after it.
        val order = byAddress.keys.sortedWith(compareBy({ it != engineAddress }, { it }))
        val present = ArrayList<Int>()
        val found = LinkedHashMap<String, String>()
        var engines = emptySet<String>()
        for ((i, address) in order.withIndex()) {
            progress(i, order.size)
            if (!isThere(address)) continue
            present.add(address)
            val here = byAddress.getValue(address)
            val systems = here.groupBy { systemOf(it.module) }.mapValues { (_, all) ->
                all.filter { engineOf(it.module) in engines }.ifEmpty { all }
            }
            val pool = systems.values.flatten()
            if (pool.distinctBy { it.ecu!!.valuesAt }.size == 1 && systems.size == 1) {
                // Only one thing it can be, so there is nothing to ask.
                found[pool.first().module] = pool.first().name
                if (address == engineAddress) engines = pool.mapNotNull { engineOf(it.module) }.toSet()
                continue
            }
            // Systems behind one address can share a request, so it is asked once.
            val answered = HashMap<Int, Int>()
            for (candidates in systems.values) {
                val best = fits(pack, candidates) { p -> answered.getOrPut(p.id) { ask(p, address) ?: NOBODY } }
                if (address == engineAddress) engines += best.mapNotNull { engineOf(it.module) }
                val first = best.firstOrNull() ?: continue
                if (best.distinctBy { it.ecu!!.valuesAt }.size == 1) {
                    found[first.module] = first.name
                } else if (best.all { it.module == first.module }) {
                    // The module is certain and its year is not.
                    found[first.module] = ""
                }
            }
        }
        return Found(present.sorted(), found)
    }

    /** A model the car could be, and how many of its answers speak for it. */
    class Guess(val model: String, val score: Int)

    /**
     * Which models this car can be, best first, for when nobody has said.
     *
     * Nothing these cars answer names the model, but few models have the same
     * modules at the same addresses with the same definitions. So every address
     * of the catalogue is asked for life, and at each one that answers, the
     * definitions of every model still in the running are tried as in [find].
     * A model earns a point for having the address and three for having the
     * definition that fits best there; one without a module at an address where
     * the car has one loses three.
     *
     * [year] is the model year the VIN gives, or null. It only separates models
     * that are level, as it cannot be trusted further: outside North America a
     * maker may write anything in that place.
     */
    fun guess(
        isThere: (Int) -> Boolean,
        ask: (Packed, Int) -> Int?,
        year: Int? = null,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): List<Guess> {
        val pack = catalogue.pack ?: return emptyList()
        val all = catalogue.namedModules.flatMap { catalogue.variantsOf(it) }.filter { it.ecu != null }
        val byAddress = all.groupBy { it.ecu!!.tx }
        val present = byAddress.keys.sorted().withIndex().filter { (i, address) ->
            progress(i, byAddress.size)
            isThere(address)
        }.map { it.value }
        if (present.isEmpty()) return emptyList()
        val score = catalogue.models.associateWith { 0 }.toMutableMap()
        for (address in present) {
            val has = byAddress.getValue(address).mapTo(HashSet()) { catalogue.modelOf(it.module) }
            for (m in score.keys) score[m] = score.getValue(m) + if (m in has) 1 else -3
        }
        // The addresses with most to choose from first: they separate the most.
        val order = present.sortedByDescending { a -> byAddress.getValue(a).distinctBy { it.ecu!!.valuesAt }.size }
        for ((i, address) in order.withIndex()) {
            progress(i, order.size)
            // Three points an address are all that is left to win, so a model
            // further behind than that cannot come back.
            val top = score.values.max()
            val left = 3 * (order.size - i)
            val running = score.filterValues { it >= top - left }.keys
            if (running.size == 1) break
            val here = byAddress.getValue(address).filter { catalogue.modelOf(it.module) in running }
            if (here.distinctBy { it.ecu!!.valuesAt }.size < 2) continue
            val answered = HashMap<Int, Int>()
            val best = fits(pack, here) { p -> answered.getOrPut(p.id) { ask(p, address) ?: NOBODY } }
            for (m in best.mapTo(HashSet()) { catalogue.modelOf(it.module) }) score[m] = score.getValue(m) + 3
        }
        val top = score.values.max()
        val level = score.filterValues { it == top }.keys
        val ofYear = if (year == null || level.size == 1) emptySet() else level.filterTo(HashSet()) { m ->
            all.any { catalogue.modelOf(it.module) == m && it.ecu!!.tx in present && year in yearsOf(it.name) }
        }
        return score.map { (m, n) -> Guess(m, if (m in ofYear) n + 1 else n) }
            .sortedWith(compareBy({ -it.score }, { it.model }))
    }

    /** One definition while it is being tried: what it would ask, and how it is doing. */
    private class Trial(val variants: List<Catalogue.Variant>, val requests: List<List<Packed>>) {
        var next = 0
        /** The best it can still score, by the rule of [Catalogue.bestFits]. */
        var bound = requests.size
        val done get() = next == requests.size
    }

    /**
     * [Catalogue.bestFits], asking only what can still change it.
     *
     * An address of a PSA model can have a hundred definitions and hundreds of
     * requests between them. The one that could still score highest is tried
     * first and a question it misses drops it, so the wrong ones cost a
     * question or two each and not all of theirs.
     */
    private fun fits(
        pack: EcuPack,
        candidates: List<Catalogue.Variant>,
        sizeOf: (Packed) -> Int,
    ): List<Catalogue.Variant> {
        val trials = candidates.filter { it.size > 0 }.groupBy { it.ecu!!.valuesAt }.values.map { same ->
            Trial(same, pack.valuesOf(same.first().ecu!!).mapNotNull { it.packed }.groupBy { it.id }.values.toList())
        }
        while (true) {
            val top = trials.maxOfOrNull { it.bound } ?: return emptyList()
            if (top <= 0) return emptyList()
            val leading = trials.filter { it.bound == top }
            val t = leading.firstOrNull { !it.done } ?: return leading.flatMap { it.variants }
            val rows = t.requests[t.next++]
            val size = sizeOf(rows.first())
            if (size == NOBODY || !rows.all { it.fits(size) }) t.bound -= 3
        }
    }

    private fun systemOf(module: String) = module.substringBefore(SEPARATOR, "")

    private fun engineOf(module: String) = module.substringAfter(SEPARATOR, "").ifEmpty { null }

    companion object {
        private const val SEPARATOR = " · "

        /**
         * Where an engine is, in the order to look: 7E0; 7E7 in Hyundais and
         * Kias with the older D engines, a Sonata NF CRDi among them; 6A8 in
         * PSA; and on the K-line of pin 7 in Hyundais and Kias before CAN.
         */
        val ENGINES = listOf(0x7E0, 0x7E7, 0x6A8, KLine.address(7, 0x11), KLine.address(7, 0x12))

        /** Asked and refused, or not answered. */
        private const val NOBODY = -1

        private val YEARS = Regex("""\b(?:19|20)\d\d(?:-(?:19|20)\d\d)?\b""")

        /** The years a variant's name says: "2006, 2008-2010 [0224e0]". */
        fun yearsOf(variant: String): Set<Int> =
            YEARS.findAll(variant.substringBefore('[')).flatMapTo(HashSet()) { m ->
                val ends = m.value.split('-').map { it.toInt() }
                ends.first()..ends.last()
            }

        /** The model year in a VIN's tenth place, from 2001 to 2030, or null. */
        fun yearOf(vin: String?): Int? {
            val c = vin?.trim()?.uppercase()?.getOrNull(9) ?: return null
            val i = "123456789ABCDEFGHJKLMNPRSTVWXY".indexOf(c)
            return if (i < 0) null else 2001 + i
        }
    }
}
