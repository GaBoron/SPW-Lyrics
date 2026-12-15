package dev.gaboron.spwlyrics.application.generation

import kotlin.math.exp

/**
 * A forced alignment may find a few common sounds in completely unrelated singing.
 * Contrast ordered label peaks with the same labels in five different orders, so neither
 * line length nor a plentiful vowel can win by itself. This diagnostic emits no boundaries.
 * The max-plus scan uses a single score row and cannot consume a frame twice.
 */
internal fun orderSupport(
    letters: Map<Char, Int>, blank: Int, checkActive: () -> Unit,
    frames: Array<FloatArray>, readings: List<String>,
): Double {
    val n = readings.sumOf { it.length }
    if (n < 6 || n > frames.size || n.toLong() * frames.size > 1_200_000L) return 1.0
    val ids = IntArray(n)
    var index = 0
    for (reading in readings) for (c in reading) {
        val id = letters[c] ?: return 1.0
        if (id !in frames.first().indices || id == blank) return 1.0
        ids[index++] = id
    }
    val labels = letters.values.filter { it in frames.first().indices && it != blank }
    val best = DoubleArray(frames.size) { t -> 0.5 * labels.maxOf { frames[t][it].toDouble() } }
    fun score(order: IntArray): Double {
        val row = DoubleArray(n + 1) { if (it == 0) 0.0 else Double.NEGATIVE_INFINITY }
        for (t in frames.indices) {
            if (t % 128 == 0) checkActive()
            for (j in minOf(t, n - 1) downTo maxOf(0, n - frames.size + t)) {
                row[j + 1] = maxOf(row[j + 1], row[j] + frames[t][order[j]] - best[t])
            }
        }
        return row[n] / n
    }
    fun interleave(step: Int, first: Int): IntArray {
        val order = IntArray(n)
        var k = 0
        for (offset in 0 until step) for (j in (offset + first) % step until n step step) order[k++] = ids[j]
        return order
    }
    val ordered = score(ids)
    val controls = doubleArrayOf(
        score(ids.reversedArray()), score(interleave(2, 1)), score(interleave(2, 0)),
        score(IntArray(n) { ids[(it + n / 2) % n] }), score(interleave(3, 2)),
    )
    controls.sort()
    val contrast = ordered - controls[2]
    // A soft penalty when the order is contradicted or weak peaks cannot beat chance
    // over even a three-label fragment. Neither a short line nor an exact match needs this.
    val debt = maxOf(-3.0 * (contrast + 0.03), kotlin.math.ln(0.1) - ordered - 3.0 * contrast)
    return exp((-3.0 * debt).coerceIn(-1.5, 0.0))
}
