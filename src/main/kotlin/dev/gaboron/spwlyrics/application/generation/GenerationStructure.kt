package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * Rescore a voice's existing paths before song-level selection. Freeze references first:
 * evidence borrowed from another chorus must never turn this occurrence into a new anchor.
 * Neither path boundaries nor reliability are edited here.
 */
internal fun withStructurePriors(
    targets: List<AlignmentTarget>,
    candidates: List<List<SongCandidate>>,
    signal: GenerationSignal,
    checkActive: () -> Unit = {},
): List<List<SongCandidate>> {
    require(targets.size == candidates.size)
    val result = candidates.toMutableList()
    for (indices in targets.indices.groupBy { targets[it].voice }.values) {
        val voice = structureScores(
            indices.map { lyricKey(targets[it].text) }, indices.map { candidates[it] }, signal, checkActive,
        )
        indices.forEachIndexed { k, i -> result[i] = voice[k] }
    }
    return result
}

private fun structureScores(
    keys: List<String>,
    candidates: List<List<SongCandidate>>,
    signal: GenerationSignal,
    checkActive: () -> Unit,
): List<List<SongCandidate>> {
    val best = candidates.map { row -> row.maxByOrNull { it.score } }
    val references = mutableMapOf<String, Int>()
    for ((i, hit) in best.withIndex()) {
        checkActive()
        if (hit == null || keys[i].isEmpty() || hit.reliability < 0.70 || hit.score < 0.60) continue
        val words = hit.match.words
        if (words.size < 2 || !words.validPhrase()) continue
        val ambiguous = candidates[i].any { other ->
            val alternative = other.match.words
            other.score >= hit.score - 0.04 && (alternative.size != words.size || words.indices.any { k ->
                abs(alternative[k].startMs - words[k].startMs) > 150 ||
                    abs(alternative[k].endMs - words[k].endMs) > 150
            })
        }
        if (ambiguous) continue
        val old = references[keys[i]]
        if (old == null || hit.reliability > (best[old]?.reliability ?: 0.0)) references[keys[i]] = i
    }

    return candidates.mapIndexed { i, row ->
        checkActive()
        val lead = best[i]
        if (lead == null || row.size < 2 || !lead.match.words.validPhrase()) return@mapIndexed row
        val pulse = localPulse(lead.match.words, signal)
        val source = references[keys[i]]
        val ref = source?.takeIf { it != i }?.let { best[it] }
        val repeat = if (ref == null) null else compareSinging(ref.match.words, lead.match.words, signal, checkActive)
        if (pulse == null && repeat == null) return@mapIndexed row

        // Repeated neighbouring lines strengthen a refrain; an isolated repeated phrase is weaker.
        val context = source != null && listOf(-1, 1).any { d ->
            val neighbour = keys.getOrNull(i + d)
            !neighbour.isNullOrEmpty() && neighbour == keys.getOrNull(source + d)
        }
        val evidence = DoubleArray(row.size) { index ->
            val words = row[index].match.words
            if (!words.validPhrase() || abs(words.first().startMs - lead.match.words.first().startMs) > 300 ||
                abs(words.last().endMs - lead.match.words.last().endMs) > 300
            ) return@DoubleArray 0.0
            val rhythm = pulse?.agreement(words) ?: 0.0
            val transfer = repeat?.agreement(words) ?: 0.0
            0.007 * rhythm + (if (context) 0.025 else 0.017) * transfer
        }
        // A cost relative to the best supported option, never a boost over the acoustic
        // score. A match below the abstention threshold cannot be rescued by repetition.
        val ceiling = evidence.max()
        row.mapIndexed { index, candidate ->
            val cost = (ceiling - evidence[index]) * (1 - 0.65 * lead.reliability)
            candidate.copy(score = (candidate.score - cost).coerceAtLeast(0.0))
        }
    }
}

private fun lyricKey(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

private fun List<LyricWord>.validPhrase() =
    isNotEmpty() && first().startMs >= 0 && last().endMs - first().startMs in 300..26_000 &&
        indices.all { i -> this[i].endMs > this[i].startMs && (i == 0 || this[i].startMs >= this[i - 1].endMs) }

private class Pulse(val origin: Long, val period: Long, val support: Double) {
    fun affinity(ms: Long): Double {
        val distance = abs(ms % period)
        return (1 - minOf(distance, period - distance) / (period * 0.18)).coerceAtLeast(0.0)
    }

    fun agreement(words: List<LyricWord>): Double {
        var sum = 0.0
        for ((i, word) in words.withIndex()) {
            val phase = affinity(word.startMs - origin)
            val interval = if (i == 0) phase else affinity(word.startMs - words[i - 1].startMs)
            sum += phase * 0.65 + interval * 0.35
        }
        return support * sum / words.size
    }
}

/** Estimate a local pulse only when at least four independent attacks support the same grid. */
private fun localPulse(words: List<LyricWord>, signal: GenerationSignal): Pulse? {
    val peaks = mutableListOf<Long>()
    val end = words.last().endMs
    for (ms in words.first().startMs until end step 10) {
        val onset = signal.onset(ms)
        if (onset < 0.20 || onset < signal.onset(ms - 10) || onset <= signal.onset(ms + 10)) continue
        if (peaks.isEmpty() || ms - peaks.last() >= 160) peaks += ms
        else if (onset > signal.onset(peaks.last())) peaks[peaks.lastIndex] = ms
    }
    if (peaks.size < 4) return null
    var best: Pulse? = null
    val origins = peaks.take(3)
    for (period in 220L..880L step 10) {
        if (peaks.last() - peaks.first() < 2.8 * period) break
        for (origin in origins) {
            val trial = Pulse(origin, period, 0.0)
            val support = peaks.sumOf { trial.affinity(it - origin) } / peaks.size
            if (support >= 0.68 && support > (best?.support ?: 0.0)) best = Pulse(origin, period, support)
        }
    }
    return best
}

private class Repetition(
    val reference: List<String>,
    val mapped: List<Pair<Double, Double>>,
    val support: Double,
) {
    fun agreement(words: List<LyricWord>): Double {
        if (words.size != reference.size) return 0.0
        var sum = 0.0
        for ((i, word) in words.withIndex()) {
            if (lyricKey(word.text) != reference[i]) return 0.0
            val (start, end) = mapped[i]
            val scale = ((end - start) * 0.35).coerceIn(65.0, 180.0)
            val boundary = (abs(word.startMs - start) + abs(word.endMs - end)) / (2 * scale)
            val duration = abs((word.endMs - word.startMs) - (end - start)) / (2 * scale)
            sum += 0.65 / (1 + boundary * boundary) + 0.35 / (1 + duration * duration)
        }
        return support * sum / words.size
    }
}

private class Contour(words: List<LyricWord>, n: Int, signal: GenerationSignal) {
    val start = words.first().startMs
    val step = (words.last().endMs - start).toDouble() / (n - 1)
    private val time = LongArray(n) { start + (it * step).roundToInt() }
    val energy = DoubleArray(n) { signal.activity(time[it]) }
    val attack = DoubleArray(n) { (signal.flux(time[it]) + signal.onset(time[it])) * 0.5 }
    val voice = DoubleArray(n) { signal.voicing(time[it]) }
    val pitch = DoubleArray(n) { signal.pitchHz(time[it]) }
    val reliability = time.sumOf { signal.reliability(it) } / n

    init {
        // Center log pitch so a transposed refrain can match, but a different melody costs more.
        val voiced = pitch.filter { it > 0 }.sorted()
        val centre = voiced.getOrNull(voiced.size / 2) ?: 1.0
        for (i in pitch.indices) pitch[i] = if (pitch[i] > 0) 12 * log2(pitch[i] / centre) else Double.NaN
    }

    fun distance(i: Int, target: Contour, j: Int): Double {
        val melody = if (pitch[i].isFinite() && target.pitch[j].isFinite())
            minOf(1.0, abs(pitch[i] - target.pitch[j]) / 5.0) * minOf(voice[i], target.voice[j]) else 0.0
        return 0.3 * abs(energy[i] - target.energy[j]) + 0.2 * abs(attack[i] - target.attack[j]) +
            0.2 * abs(voice[i] - target.voice[j]) + 0.3 * melody
    }
}

/** Banded DTW on a common fractional axis. At most 161 samples per occurrence and one warp per row. */
private fun compareSinging(
    reference: List<LyricWord>,
    target: List<LyricWord>,
    signal: GenerationSignal,
    checkActive: () -> Unit,
): Repetition? {
    if (reference.last().endMs > target.first().startMs && target.last().endMs > reference.first().startMs) return null
    val a = reference.last().endMs - reference.first().startMs
    val b = target.last().endMs - target.first().startMs
    if (a.toDouble() / b !in 0.60..1.67) return null
    val n = (maxOf(a, b) / 30).toInt().coerceIn(12, 160) + 1
    val left = Contour(reference, n, signal)
    val right = Contour(target, n, signal)
    if (minOf(left.energy.average(), right.energy.average()) < 0.15) return null
    val reliability = minOf(left.reliability, right.reliability)
    if (reliability < 0.35) return null
    // Compare with two wrong phases. Silence and featureless drones cannot support a transfer.
    val unrelated = (0 until n).sumOf { i ->
        left.distance(i, right, (i + n / 3) % n) + left.distance(i, right, (i + n / 2) % n)
    } / (2 * n)
    if (unrelated < 0.045) return null
    val band = minOf(n * 0.16, 600 / maxOf(left.step, right.step)).roundToInt()
    val move = ByteArray(n * n)
    var prev = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
    var curr = prev.copyOf()
    prev[0] = 0.0
    for (i in 0 until n) {
        if (i % 32 == 0) checkActive()
        curr.fill(Double.POSITIVE_INFINITY)
        for (j in maxOf(0, i - band)..minOf(n - 1, i + band)) {
            val diagonal = prev[j]
            val up = prev[j + 1] + 0.055
            val across = curr[j] + 0.055
            val cost = minOf(diagonal, up, across)
            move[i * n + j] = when (cost) {
                diagonal -> 0
                up -> 1
                else -> 2
            }
            curr[j + 1] = cost + left.distance(i, right, j)
        }
        val swap = prev
        prev = curr
        curr = swap
    }
    val cost = prev[n] / n
    val support = reliability * (1 - cost / minOf(0.18, unrelated * 0.70))
    if (support <= 0.0) return null
    val projection = DoubleArray(n)
    var j = n - 1
    for (i in n - 1 downTo 0) {
        val last = j
        while (move[i * n + j].toInt() == 2) j--
        projection[i] = (last + j) * 0.5
        if (move[i * n + j].toInt() == 0) j--
    }
    fun map(ms: Long): Double {
        val frame = ((ms - left.start) / left.step).coerceIn(0.0, n - 1.0)
        val base = frame.toInt()
        val next = minOf(base + 1, n - 1)
        val mapped = projection[base] + (projection[next] - projection[base]) * (frame - base)
        return right.start + mapped * right.step
    }
    return Repetition(reference.map { lyricKey(it.text) }, reference.map { map(it.startMs) to map(it.endMs) }, support)
}
