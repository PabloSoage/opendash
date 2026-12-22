package com.varuna.opendash.data

import com.varuna.opendash.protocol.KLine
import java.io.File

/**
 * A parameter catalogue, as shipped in a plugin.
 *
 * The tab-separated files come out of a GDS2 installation. Names and units are
 * localised; keys, pids, formulas and ranges are the same in every language, so
 * a plugin can carry one or several without the numbers ever diverging.
 *
 * ## The module is the thing
 *
 * A brand catalogue is every configuration the marque ever shipped: 21 382
 * parameters for Opel, spread over 221 variants. Offered as a flat list of
 * variant names — "Amplifier - NGI", "Battery Sensor Module$IBS - PSA - GME
 * Initialize EPID List" — it is unusable, and that is what this screen used to
 * offer. It also threw away the one column that makes sense of it.
 *
 * `variants.tsv` has three columns, not two: the variant, **the module it
 * belongs to**, and the key. And `modules.tsv` gives every module a CAN address
 * in decimal — 2016 is 0x7E0, the engine. So the catalogue already knows which
 * module owns a parameter and where that module answers, which is enough to
 * turn the list into something a person can read and a car can be asked about:
 * the four modules that answer on this vehicle account for 5 941 parameters,
 * and the engine alone for 4 080.
 *
 * It also fixes a quieter fault. Every catalogue parameter used to be requested
 * from the engine, whatever module it belonged to, so a body module parameter
 * was asked of something that had never heard of it and was silently dropped.
 */
class Catalogue(
    val brand: String,
    val parameters: List<Parameter>,
    val variants: List<Variant>,
    val modules: List<Module>,
    /**
     * The catalogue's identifiers are UDS data identifiers throughout.
     *
     * Declared by the plugin (`"protocol": "uds"` in `plugin.json`). It matters
     * below 0x100: GDS2 lists mode 01 PIDs among its rows, so to a GM catalogue
     * `0x000C` is engine speed over OBD, while PIWIS and ODIS mean data
     * identifier 0x000C, read with `22 00 0C`, which is something else.
     */
    val uds: Boolean = false,
    /** The definitions of a catalogue that packs many values in an answer. */
    val pack: EcuPack? = null,
) {
    class Parameter(
        val key: String,
        val name: String,
        val pid: Int,
        val bytes: Int,
        val formula: String,
        val unit: String,
        val min: Double,
        val max: Double,
        /** Set when the value is a piece of a longer answer. See [EcuPack]. */
        val packed: Packed? = null,
        states: Map<Long, String>? = null,
    ) {
        // Worked out once. The poller scales and names every reading of every
        // row, and doing it from the text each time was two regular
        // expressions, two number parses and three string builds per sample.
        private val scaling = Scaling.parse(formula)

        /** What its values mean, when they are states and not quantities. */
        val states: Map<Long, String>? = states ?: scaling.states

        /**
         * What makes this row different from every other one on screen.
         *
         * Not the key: a catalogue key is nowhere near unique. Of this marque's
         * 11 480 keys, 2 859 carry more than one distinct parameter — key
         * 8483_6763 is twenty-eight different "Vehicle Speed" rows, each with
         * its own identifier and its own scaling, and 5857_51909 is thirty-seven
         * "Dummy EPID". A key names a concept; this names a row.
         */
        val signature: String
            get() = rowKey.substring(4)

        /**
         * How a parameter is named in every map that holds one — the selection,
         * the live values, the chart series, the list itself.
         *
         * Written once because it has to agree in all of them: the screen looks
         * up a row's value by this, and if the monitor spells it any other way
         * the numbers simply never arrive, with nothing on screen to say why.
         */
        val rowKey: String
            get() = rowKeyMade ?: "cat:$name|$pid|$bytes|$formula|$unit".also { rowKeyMade = it }
        private var rowKeyMade: String? = null

        /** How the identifier is written wherever a row has to name it. */
        val identifierText: String
            get() = identifierMade ?: describe().also { identifierMade = it }
        private var identifierMade: String? = null

        private fun describe(): String {
            val p = packed ?: return String.format(java.util.Locale.ROOT, "0x%04X", pid)
            val whole = p.shift == 0 && p.bits == p.bytes * 8
            return p.request.joinToString("") { String.format(java.util.Locale.ROOT, "%02X", it) } +
                "@" + p.at + (if (whole) "" else "." + p.shift)
        }

        /** Whether this tool can ask for it and turn the answer into a number. */
        val requestable: Boolean
            get() = packed != null || (pid in 0..0xffff && bytes in 1..4)

        /** Whether a module that answered [size] bytes of data can hold this row. */
        fun fits(size: Int): Boolean = packed?.fits(size) ?: (size == bytes)

        /** The name of the state [value] is, or null when it is a quantity. */
        fun stateOf(value: Double): String? =
            states?.get(value.toLong())?.takeIf { it.isNotEmpty() && value == Math.rint(value) }

        /**
         * True when this row is one bit of a packed byte — a state, not a
         * measurement.
         *
         * Most of the catalogue is these: 16 347 of Opel's 21 381 rows carry no
         * unit, and the great majority of those are masks of a single bit with
         * names like "A/C Compressor Clutch Relay Command". Shown as 1.00 and
         * 0.00 with no unit they look like a measurement whose unit nobody
         * could determine, which is unsettling enough to leave unticked. They
         * are on and off.
         */
        val isFlag: Boolean
            get() = states == null && (packed?.let { it.bits == 1 } ?: scaling.flag)

        /**
         * Apply the catalogue's own scaling. The grammar is small — a factor
         * and an offset, or a shift and a mask for status bits — and anything
         * outside it returns the raw value rather than a wrong one.
         */
        fun scale(raw: Long): Double? = when (scaling.kind) {
            Scaling.LINEAR -> signedIfItMustBe(raw) * scaling.factor + scaling.offset
            Scaling.BITS -> ((raw shr scaling.shift) and scaling.mask).toDouble()
            else -> null
        }

        /**
         * Two's complement, where the catalogue says the quantity goes negative.
         *
         * An injector balancing rate runs from -0.256 to +0.254 ms, which is a
         * signed byte times 0.002 — and read as an unsigned one, a cylinder
         * trimming -0.052 ms reports +0.460, outside the range the catalogue
         * itself declares for it. Four cylinders, two of them nonsense, on the
         * screen somebody is using to judge injectors.
         *
         * The rule is narrow on purpose: a declared minimum below zero **and**
         * no offset in the formula. A temperature reading `(X(0)*1)-40` also
         * goes negative and is plainly unsigned, and it is excluded by having
         * an offset. Measured across this car's 204 answering identifiers: 33
         * rows qualify, 13 of them come back into their declared range, and
         * none leaves it — a raw below 128 reads the same either way.
         */
        private fun signedIfItMustBe(raw: Long): Long {
            if (min >= 0 || scaling.offset != 0.0) return raw
            val bits = bytes * 8
            if (bits >= 64) return raw
            val sign = 1L shl (bits - 1)
            return if (raw and sign != 0L) raw - (1L shl bits) else raw
        }
    }

    /**
     * A formula, read once.
     *
     * GDS2 packages of different years write the same thing in different ways:
     * `(X(0)*0.25)+0`, `y=(0.25x+0)/1`, `X(0)/64`. The later ones (gm-global,
     * gm-china) also write states in the formula, `([0,0],No),([1,1],Yes)`.
     * What is none of these stays unscaled, and the row shows no number.
     */
    internal class Scaling(
        val kind: Int,
        val factor: Double = 1.0,
        val offset: Double = 0.0,
        val shift: Int = 0,
        val mask: Long = -1,
        val states: Map<Long, String>? = null,
    ) {
        val flag: Boolean get() = kind == BITS && mask == 1L

        companion object {
            const val NONE = 0
            const val LINEAR = 1
            const val BITS = 2

            private const val N = """([+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)"""
            private val PRODUCT = Regex("""\(X\(0\)\*$N\)$N""")
            private val MASKED = Regex("""\(X\(0\)>>(\d+)\)&(0x[0-9a-fA-F]+)""")
            private val QUOTIENT = Regex("""y=\(${N}x\+$N\)/$N""")
            private val DIVIDED = Regex("""X\(0\)/$N""")
            private val SHIFTED = Regex("""X\(0\)<<(\d+)""")
            private val STATE = Regex("""\(\[(\d+),(\d+)],([^()]*)\)""")
            private val NOTHING = Scaling(NONE)
            private val PLAIN = Scaling(LINEAR)

            /** Ranges are written out only when short; a long one is not a state. */
            private const val WIDEST_STATE = 64L

            // A catalogue has tens of thousands of rows and a few hundred
            // formulas, so each is read once per process.
            private val known = java.util.concurrent.ConcurrentHashMap<String, Scaling>()

            fun parse(formula: String): Scaling {
                // A packed row's formula is its place in the answer, one per row.
                if ('@' in formula) return NOTHING
                return known.getOrPut(formula) { read(formula) }
            }

            private fun read(f: String): Scaling {
                if (f == "X(0)") return PLAIN
                PRODUCT.matchEntire(f)?.let { m ->
                    return Scaling(LINEAR, m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
                }
                MASKED.matchEntire(f)?.let { m ->
                    return Scaling(BITS, shift = m.groupValues[1].toInt(), mask = m.groupValues[2].drop(2).toLong(16))
                }
                QUOTIENT.matchEntire(f)?.let { m ->
                    val (a, b, c) = m.destructured
                    val by = c.toDouble()
                    return if (by == 0.0) NOTHING else Scaling(LINEAR, a.toDouble() / by, b.toDouble() / by)
                }
                DIVIDED.matchEntire(f)?.let { m ->
                    val by = m.groupValues[1].toDouble()
                    return if (by == 0.0) NOTHING else Scaling(LINEAR, 1 / by)
                }
                SHIFTED.matchEntire(f)?.let { m ->
                    return Scaling(LINEAR, (1L shl m.groupValues[1].toInt().coerceAtMost(62)).toDouble())
                }
                if (f.startsWith("([")) {
                    val states = HashMap<Long, String>()
                    for (m in STATE.findAll(f)) {
                        val from = m.groupValues[1].toLongOrNull() ?: continue
                        val to = m.groupValues[2].toLongOrNull() ?: continue
                        if (to - from in 0 until WIDEST_STATE) for (v in from..to) states[v] = m.groupValues[3]
                    }
                    if (states.isNotEmpty()) return Scaling(LINEAR, states = states)
                }
                return NOTHING
            }
        }
    }

    /** One configuration of one module, and the parameter keys it exposes. */
    class Variant(
        val name: String,
        val module: String,
        val keys: List<String>,
        /** Its definition in the [EcuPack], for a catalogue that has one. */
        val ecu: EcuPack.Ecu? = null,
    ) {
        /** How many values it has, for a list to say. */
        val size: Int get() = ecu?.values ?: keys.size
    }

    /** A module the marque fits, and where on the bus it answers. */
    class Module(val name: String, val address: Int, val bus: String) {
        /** Only what sits on the high-speed pair is reachable over pins 6/14. */
        val reachable: Boolean get() = bus.contains("HS_PRIMARY")
    }

    /**
     * A key names a *quantity*, not a row, and several rows can carry it.
     *
     * `parameters.tsv` holds 21 382 rows under 11 480 distinct keys: 3 879 keys
     * appear more than once, because the same quantity is read differently by
     * different configurations of a module — a different identifier, a
     * different width, a different scale, sometimes a different unit for the
     * same sensor (`MAF Sensor` comes in g/s and in Hz).
     *
     * This used to be an `associateBy`, which keeps the last row for each key
     * and drops the rest without a word. That is not a smaller list, it is an
     * arbitrary one: the surviving row can carry the identifier or the width of
     * a configuration this car does not have, and reading two bytes where the
     * module sends one shifts every value after it in a streamed packet.
     */
    private val byKey: Map<String, List<Parameter>> = parameters.groupBy { it.key }

    /** Where each module answers. A name can appear at more than one address. */
    val addressesByModule: Map<String, List<Int>> =
        modules.groupBy { it.name }.mapValues { (_, m) -> m.map { it.address }.distinct().sorted() }

    /** Which modules sit at an address. More than one shares 0x7E0. */
    val modulesByAddress: Map<Int, List<String>> =
        modules.groupBy { it.address }.mapValues { (_, m) -> m.map { it.name }.distinct().sorted() }

    private val variantsByModule: Map<String, List<Variant>> = variants.groupBy { it.module }

    /** Modules that have parameters and a known address, in reading order. */
    val namedModules: List<String> =
        variantsByModule.keys.filter { it in addressesByModule }.sorted()

    fun variantsOf(module: String): List<Variant> =
        variantsByModule[module].orEmpty().sortedBy { it.name }

    /**
     * Parameters of one module, or of one variant of it when [variant] names
     * one. A module with no variant chosen is every parameter any of its
     * configurations exposes, which is the honest superset to start from.
     */
    fun parametersFor(module: String, variant: String = ""): List<Parameter> {
        val pool = variantsByModule[module].orEmpty()
        val chosen = if (variant.isEmpty()) pool else pool.filter { it.name == variant }
        val keys = LinkedHashSet<String>()
        for (v in chosen) keys.addAll(v.keys)
        // Every row for those keys, then one row per thing a person could tell
        // apart on screen. Twenty-nine engine variants between them name 4 080
        // keys carrying 9 844 rows, of which 2 606 are exact repeats — the same
        // name, identifier, width, formula and unit, listed once per variant
        // that happens to include it. Showing those is what made the list look
        // like it was full of duplicates, because it was.
        val seen = HashSet<String>()
        val out = ArrayList<Parameter>()
        // Variants share blocks: a PSA engine lists a hundred software versions
        // that read the same values.
        if (pack != null) {
            for (ecu in chosen.mapNotNull { it.ecu }.distinctBy { it.valuesAt to it.valuesLength }) {
                for (p in pack.valuesOf(ecu)) if (seen.add(p.rowKey)) out.add(p)
            }
        }
        for (k in keys) {
            for (p in byKey[k].orEmpty()) {
                if (seen.add(p.rowKey)) {
                    out.add(p)
                }
            }
        }
        return out
    }

    /**
     * The same list, kept to the identifiers [answered] by the car in front of
     * you.
     *
     * This is the only filter in this class that is not a fact about the
     * catalogue. A brand catalogue describes every configuration the marque
     * ever shipped, and no amount of reading it will say which one is parked
     * outside: the GDS2 packages carry no model-to-variant table, which is why
     * the factory tool asks the car and matches at run time. So does this.
     *
     * What that removes is not cosmetic. Without it an Astra with a four
     * cylinder A17DTJ is offered cylinders five to eight, actuator commands its
     * engine has no actuator for, and quantities from twenty-eight other
     * engines — all of them rows that would sit on screen never moving, with
     * nothing to say whether that means zero or means nobody answered.
     */
    fun keptTo(parameters: List<Parameter>, answered: Set<Int>): List<Parameter> =
        parameters.filter { it.pid in answered }

    /**
     * The variant a UDS module named itself, from its ODX file identifier.
     *
     * A VW group or Porsche module answers `22 F19E` with the name of the ODX
     * description that fits it — `EV_ECM30TDI0117P5907401Q` — and the factory
     * tool picks the variant by exactly that. PIWIS variants are written
     * `<range>/<name>_<revision>` (`E2/EV_ECM30TDI0117P5907401Q_001`), so the
     * match is on the name between the slash and the revision, case aside.
     * Null when no variant of [module] carries it.
     */
    fun variantForOdx(module: String, odx: String?): String? {
        val wanted = odx?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
        val names = variantsOf(module).map { it.name }
        fun bare(name: String) = name.substringAfterLast('/').uppercase()
        return names.firstOrNull { bare(it) == wanted }
            ?: names.firstOrNull { bare(it).substringBeforeLast('_') == wanted }
            ?: names.firstOrNull { bare(it).startsWith(wanted) }
    }

    /**
     * The model a module name belongs to, where the catalogue says.
     *
     * PIWIS names its modules `<model>: <module>` — "Cayenne (92A): DME V6
     * Diesel from model year 2012 (C)" — so the model is everything before the
     * first `: `. A GDS2 catalogue does not, and has no models.
     */
    fun modelOf(module: String): String = module.substringBefore(": ", "")

    /** The module name without its model, for a list already kept to one. */
    fun shortName(module: String): String = module.substringAfter(": ", module)

    /** Every model the catalogue names, in reading order. Empty for most. */
    val models: List<String> = namedModules.map { modelOf(it) }.filter { it.isNotEmpty() }.distinct().sorted()

    /**
     * Models a VIN can be, from the type code in its positions 7 and 8.
     *
     * Porsche writes the type there: WP1ZZZ**92**Z… is a Cayenne 92A,
     * WP0ZZZ**97**Z… a Panamera 970 or 971, WP1ZZZ**9Y**Z… a Cayenne 9YA. The
     * model names carry the same code in brackets, "(92A)", so the match is
     * the code's first two characters against the VIN's. It matters because
     * one ODX name can belong to two models: EV_ECM30TDI0117P5907401L is the
     * engine of both the Cayenne 92A (E2/…) and the Panamera 970 (G1/…).
     */
    fun modelsForVin(vin: String?): List<String> {
        val code = vin?.trim()?.takeIf { it.length >= 8 }?.substring(6, 8)?.uppercase() ?: return emptyList()
        return models.filter { model ->
            BRACKETED.findAll(model).any { it.groupValues[1].take(2).uppercase() == code }
        }
    }

    /**
     * Which module at [address] named itself [odx] (its F19E), and in which of
     * its variants: the module and variant to take, or null.
     *
     * Kept to [model] when one is given. Where two modules of that model at
     * that address carry the name, the first in reading order is taken.
     */
    fun locate(odx: String?, address: Int, model: String = ""): Pair<String, String>? {
        if (odx.isNullOrBlank()) return null
        val names = modulesByAddress[address].orEmpty()
            .filter { it in variantsByModule && (model.isEmpty() || modelOf(it) == model) }
        for (name in names) {
            val variant = variantForOdx(name, odx) ?: continue
            return name to variant
        }
        return null
    }

    /**
     * Which definition a module is, from what it [answered]: request id (see
     * [Packed.id]) to bytes of data, for a pool of [candidates].
     *
     * Hyundai and PSA modules do not name themselves the way a VW group one
     * does. What tells two definitions apart is what they can be asked: the
     * right one's requests are all answered, and the answers are long enough
     * for its values. Null when nothing was answered or two fit equally well
     * and are not the same block.
     */
    fun bestFit(candidates: List<Variant>, answered: Map<Int, Int>): Variant? {
        val best = bestFits(candidates, answered)
        return best.firstOrNull()?.takeIf { best.distinctBy { v -> v.ecu!!.valuesAt }.size == 1 }
    }

    /** Every one of [candidates] that fits best, more than one when nothing tells them apart. */
    fun bestFits(candidates: List<Variant>, answered: Map<Int, Int>): List<Variant> {
        val pack = pack ?: return emptyList()
        // Definitions share blocks, and a PSA address lists hundreds of them.
        val scores = HashMap<Long, Int>()
        val scored = candidates.filter { it.ecu != null && it.size > 0 }.map { v ->
            v to scores.getOrPut(v.ecu!!.valuesAt) {
                var score = 0
                for ((id, rows) in pack.valuesOf(v.ecu).groupBy { it.pid }) {
                    val size = answered[id]
                    score += if (size != null && rows.all { it.fits(size) }) 1 else -2
                }
                score
            }
        }
        val top = scored.maxOfOrNull { it.second } ?: return emptyList()
        return if (top <= 0) emptyList() else scored.filter { it.second == top }.map { it.first }
    }

    /** Where the modules of a catalogue that says so answer, by request address. */
    val answerIds: Map<Int, Set<Int>> =
        pack?.ecus?.values.orEmpty().groupBy { it.tx }.mapValues { (_, e) -> e.map { it.rx }.toSet() }

    /** How its K-line modules are asked for their faults, the commonest way first. */
    val faultRequests: Map<Int, List<ByteArray>> =
        pack?.ecus?.values.orEmpty().filter { it.faultRequest != null }.groupBy { it.tx }.mapValues { (_, e) ->
            e.groupBy { it.faultRequest!!.toList() }.entries.sortedByDescending { it.value.size }
                .map { it.key.toByteArray() }
        }

    /**
     * The widths the catalogue lists for each identifier among [parameters],
     * which is what splitting a batched `22` answer needs to go on before the
     * module has answered anything. See Diagnostics.readDataByIdentifiers.
     */
    fun widthsOf(parameters: List<Parameter>): Map<Int, Set<Int>> =
        parameters.groupBy { it.pid }.mapValues { (_, rows) -> rows.map { it.bytes }.toSet() }

    companion object {
        private val BRACKETED = Regex("\\(([0-9A-Za-z]{3,4})\\)")
        private val PROTOCOL_UDS = Regex("\"protocol\"\\s*:\\s*\"uds\"")

        /** Load a brand directory: parameters, variants and modules. */
        fun load(directory: File, language: String = "en"): Catalogue? {
            val suffix = if (language == "en") "" else ".$language"
            val params = File(directory, "parameters$suffix.tsv")
                .takeIf { it.exists() } ?: File(directory, "parameters.tsv")
            if (!params.exists()) return null

            val parameters = params.useLines { lines ->
                lines.drop(1).mapNotNull { parseParameter(it) }.toList()
            }

            val variantsFile = File(directory, "variants$suffix.tsv")
                .takeIf { it.exists() } ?: File(directory, "variants.tsv")
            // variant -> module, and variant -> keys. Keyed by variant name
            // because the same name never belongs to two modules, and reading
            // the module from the row is what makes the grouping possible.
            val ownerOf = HashMap<String, String>()
            val keysOf = HashMap<String, MutableList<String>>()
            if (variantsFile.exists()) {
                variantsFile.useLines { lines ->
                    lines.drop(1).forEach { line ->
                        val c = line.split('\t')
                        if (c.size >= 3 && c[0].isNotEmpty()) {
                            ownerOf.putIfAbsent(c[0], c[1])
                            keysOf.getOrPut(c[0]) { ArrayList() }.add(c[2])
                        }
                    }
                }
            }
            val variants = keysOf.map { (name, keys) ->
                Variant(name, ownerOf[name].orEmpty(), keys)
            }

            val modules = File(directory, "modules.tsv").let { f ->
                if (!f.exists()) emptyList() else f.useLines { lines ->
                    lines.drop(1).mapNotNull { line ->
                        val c = line.split('\t')
                        val address = c.getOrNull(1)?.trim()?.toIntOrNull()
                        if (c.size >= 3 && address != null) Module(c[0], address, c[2]) else null
                    }.distinctBy { it.name to it.address }.toList()
                }
            }

            val uds = File(directory, "plugin.json").takeIf { it.isFile }?.readText()
                ?.let { PROTOCOL_UDS.containsMatchIn(it) } ?: false

            // A pack describes everything its ECUs can be asked, including the
            // few rows of theirs that also fit parameters.tsv, which is there
            // for versions of this app that do not know packs.
            val pack = EcuPack.open(directory, suffix)
            if (pack != null && pack.fitted.isNotEmpty()) {
                val names = HashMap<Pair<String, String>, String>()
                val owned = pack.fitted.map { f ->
                    val module = names.getOrPut(f.model to f.module) { f.model + ": " + f.module }
                    Variant(f.variant, module, emptyList(), pack.ecus.getValue(f.ecu))
                }
                return Catalogue(
                    directory.name, emptyList(), owned,
                    owned.map { Module(it.module, it.ecu!!.tx, if (KLine.isKLine(it.ecu.tx)) "K_LINE" else "HS_CAN_500k") }.distinctBy { it.name to it.address },
                    uds, pack,
                )
            }

            return Catalogue(directory.name, parameters, variants, modules, uds)
        }

        private fun parseParameter(line: String): Parameter? {
            val c = line.split('\t')
            if (c.size < 8) return null
            return Parameter(
                key = c[0],
                name = c[1],
                pid = c[2].toIntOrNull() ?: return null,
                bytes = c[3].toIntOrNull() ?: return null,
                formula = c[4],
                unit = c[5],
                min = c[6].toDoubleOrNull() ?: 0.0,
                max = c[7].toDoubleOrNull() ?: 0.0,
            )
        }
    }
}
