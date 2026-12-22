package com.varuna.opendash.data

import com.varuna.opendash.obd.Fault
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * What a catalogue says a fault code means.
 *
 * `faults.tsv.gz` is one row per module, code and raw value: module, code, raw
 * (hex), and the text in up to three languages. A quarter of a million rows for
 * Porsche, so it is read through once per question and nothing of it is kept.
 *
 * VW group modules are looked up by the raw bytes and not by the code. Their
 * three bytes are a number of the maker's own (0x106207 is what the factory
 * tool shows as B1148 11), and spelling them as SAE would show a code that
 * does not exist.
 */
object FaultTexts {

    const val FILE = "faults.tsv.gz"

    class Meaning(val code: String, val text: String)

    /**
     * The meaning of each of [wanted], by [Fault.hex]. [modules] are the
     * catalogue names the asked module can have: the same number means
     * different things in different ones, so a row of one of them wins. A
     * meaning from elsewhere is only taken when every module agrees on it.
     */
    fun find(directory: File, wanted: Collection<Fault>, modules: Set<String>, language: String): Map<String, Meaning> {
        val file = File(directory, FILE)
        if (!file.isFile || wanted.isEmpty()) return emptyMap()
        val byHex = wanted.associateBy { it.hex }
        val bySae = wanted.filter { !it.hasType }.groupBy { it.sae }
        val own = HashMap<String, Meaning>()
        val others = HashMap<String, Meaning?>()
        GZIPInputStream(file.inputStream().buffered()).bufferedReader().useLines { lines ->
            val it = lines.iterator()
            val head = if (it.hasNext()) it.next().split('\t') else return emptyMap()
            val column = head.indexOf("text_$language").takeIf { i -> i > 0 } ?: 3
            while (it.hasNext()) {
                val c = it.next().split('\t')
                if (c.size < 4) continue
                val hits = byHex[c[2]]?.let { f -> listOf(f) } ?: bySae[c[1].take(5)] ?: continue
                val text = c.getOrNull(column)?.takeIf { t -> t.isNotEmpty() } ?: c[3]
                for (f in hits) {
                    val meaning = Meaning(c[1], text)
                    if (c[0] in modules) own.putIfAbsent(f.hex, meaning)
                    else if (f.hex !in others) others[f.hex] = meaning
                    else if (others[f.hex]?.text != text) others[f.hex] = null
                }
            }
        }
        val out = HashMap<String, Meaning>()
        for ((hex, m) in others) if (m != null) out[hex] = m
        out.putAll(own)
        return out
    }

    /** The same from the definitions of an [EcuPack]: the first that knows a code. */
    fun find(pack: EcuPack, ecus: List<EcuPack.Ecu>, wanted: Collection<Fault>): Map<String, Meaning> {
        val out = HashMap<String, Meaning>()
        for (ecu in ecus.distinctBy { it.faultsAt }.take(MOST_DEFINITIONS)) {
            val missing = wanted.filter { it.hex !in out }
            if (missing.isEmpty()) break
            val texts = pack.faultsOf(ecu)
            for (f in missing) {
                // P000600 with its failure type, or P0006 where the maker has none.
                val text = texts[f.sae + f.hex.takeLast(2)]
                    ?: texts[f.sae]
                    ?: texts[f.sae + "00"].takeIf { !f.hasType }
                    ?: continue
                out[f.hex] = Meaning(f.code, text)
            }
        }
        return out
    }

    private const val MOST_DEFINITIONS = 40
}
