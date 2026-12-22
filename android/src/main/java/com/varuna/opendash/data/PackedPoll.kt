package com.varuna.opendash.data

/**
 * Polling values that share answers.
 *
 * Thirty values of a Hyundai engine come in the one answer to `22 E0 01`, so
 * what is asked is the request, once a lap, and every row that lives in its
 * answer is filled from it. Asking per row would read the same message thirty
 * times over.
 */
class PackedPoll(private val read: (module: Int, request: ByteArray) -> ByteArray?) {

    fun lap(
        targets: List<Monitor.Target>,
        running: () -> Boolean,
        record: (Monitor.Target, Double?) -> Unit,
    ) {
        for ((key, sharing) in targets.groupBy { it.module to it.packed!!.id }) {
            if (!running()) return
            val answer = read(key.first, sharing.first().packed!!.request)
            for (t in sharing) record(t, answer?.let { t.packed!!.decode(it) })
        }
    }
}
