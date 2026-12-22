package com.varuna.opendash.data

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
 *    Those are alternatives, and the engine found at 7E0 says which.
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
        engineAddress: Int,
        isThere: (Int) -> Boolean,
        ask: (Packed, Int) -> Int?,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): Found {
        val pack = catalogue.pack ?: return Found(emptyList(), emptyMap())
        val byAddress = catalogue.namedModules.filter { catalogue.modelOf(it) == model }
            .flatMap { catalogue.variantsOf(it) }
            .filter { it.ecu != null }
            .groupBy { it.ecu!!.tx }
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

    private companion object {
        const val SEPARATOR = " · "

        /** Asked and refused, or not answered. */
        const val NOBODY = -1
    }
}
