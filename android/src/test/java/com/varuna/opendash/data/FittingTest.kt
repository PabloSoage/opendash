package com.varuna.opendash.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Every car a catalogue describes, made up from its own definitions and looked for again. */
class FittingTest {

    private class Score {
        var cars = 0
        var there = 0
        var right = 0
        var module = 0
        var wrong = 0
        var asked = 0
        var most = 0
    }

    /** A car: the definition behind each module it has. It answers those requests and refuses the rest. */
    private fun check(c: Catalogue, model: String, car: List<Catalogue.Variant>, s: Score) {
        val pack = c.pack!!
        val has = car.groupBy { it.ecu!!.tx }.mapValues { (_, all) ->
            val sizes = HashMap<Int, Int>()
            for (v in all) for (p in pack.valuesOf(v.ecu!!)) {
                val k = p.packed!!
                sizes[k.id] = maxOf(sizes[k.id] ?: 0, k.at + k.bytes - k.header)
            }
            sizes
        }
        var asked = 0
        val r = Fitting(c).find(
            model, 0x7E0,
            isThere = { it in has },
            ask = { p, address -> asked++; has.getValue(address)[p.id] },
        )
        s.cars++
        s.asked += asked
        s.most = maxOf(s.most, asked)
        assertEquals(has.keys.sorted(), r.present)
        val blockOf = car.associate { it.module to it.ecu!!.valuesAt }
        for (v in car) if (v.size > 0) s.there++
        for ((module, variant) in r.modules) {
            val block = c.variantsOf(module).firstOrNull { it.name == variant }?.ecu?.valuesAt
            when {
                block != null && block in blockOf.values -> s.right++
                variant.isEmpty() && module in blockOf -> s.module++
                else -> s.wrong++
            }
        }
    }

    @Test
    fun theCarsOfTheRealCatalogues() {
        val root = System.getenv("OPENDASH_PLUGINS")
        assumeTrue("OPENDASH_PLUGINS not set", root != null)
        for (brand in listOf("hyundai-scanmatik", "kia-scanmatik")) {
            val c = Catalogue.load(File(root!!, brand))!!
            val s = Score()
            for (model in c.models) {
                val modules = c.namedModules.filter { c.modelOf(it) == model }
                for ((_, ofEngine) in modules.groupBy { it.substringAfter(" · ") }) {
                    val car = ofEngine.map { c.variantsOf(it).last() }
                    if (car.any { it.ecu!!.tx == 0x7E0 }) check(c, model, car, s)
                }
            }
            println(
                "$brand: ${s.cars} cars, ${s.there} modules with values, ${s.right} found with their values, " +
                    "${s.module} found without the year, ${s.wrong} wrong, " +
                    "${s.asked / s.cars} requests a car, at most ${s.most}",
            )
            assertTrue(s.right > 0.9 * s.there)
        }
    }

    /** Here what shares an address is one or the other, so a car has one definition at each. */
    @Test
    fun theOnesWhoseModulesAreAlternatives() {
        val root = System.getenv("OPENDASH_PLUGINS")
        assumeTrue("OPENDASH_PLUGINS not set", root != null)
        for (brand in listOf("mitsubishi-mut3se", "psa-diagbox")) {
            val c = Catalogue.load(File(root!!, brand))!!
            val s = Score()
            val random = java.util.Random(1)
            for (model in c.models) {
                val car = c.namedModules.filter { c.modelOf(it) == model }.flatMap { c.variantsOf(it) }
                    .groupBy { it.ecu!!.tx }.values.map { it[random.nextInt(it.size)] }
                check(c, model, car, s)
            }
            println(
                "$brand: ${s.cars} cars, ${s.there} modules with values, ${s.right} found with their values, " +
                    "${s.module} found without the variant, ${s.wrong} wrong, " +
                    "${s.asked / s.cars} requests a car, at most ${s.most}",
            )
            assertTrue(s.wrong < 0.1 * s.there)
        }
    }
}
