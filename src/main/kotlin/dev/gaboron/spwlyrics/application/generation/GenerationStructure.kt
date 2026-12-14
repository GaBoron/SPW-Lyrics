package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sqrt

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
    repeats: Boolean = true,
    rhythm: Boolean = true,
): List<List<SongCandidate>> {
    require(targets.size == candidates.size)
    if (!repeats && !rhythm) return candidates
    val result = candidates.toMutableList()
    for (indices in targets.indices.groupBy { targets[it].voice }.values) {
        val voice = structureScores(
            indices.map { lyricKey(targets[it].text) }, indices.map { candidates[it] }, signal, checkActive,
            repeats, rhythm,
        )
        indices.forEachIndexed { k, i -> result[i] = voice[k] }
    }
    return result
}

private data class Passage(val previous: String?, val current: String, val next: String?)

private fun structureScores(
    keys: List<String>,
    candidates: List<List<SongCandidate>>,
    signal: GenerationSignal,
    checkActive: () -> Unit,
    repeats: Boolean,
    rhythm: Boolean,
): List<List<SongCandidate>> {
    val best = candidates.map { row -> row.maxByOrNull { it.score } }
    // E01: index three-line passages before pairs and isolated refrains. A common
    // line in a different verse must not displace a matching sequence by score alone.
    fun passages(i: Int): List<Passage> {
        fun adjacent(j: Int): String? {
            val a = best.getOrNull(minOf(i, j))?.match?.words?.lastOrNull() ?: return null
            val b = best.getOrNull(maxOf(i, j))?.match?.words?.firstOrNull() ?: return null
            return keys[j].takeIf { it.isNotEmpty() && b.startMs - a.endMs in 0..2_000 }
        }
        val before = adjacent(i - 1)
        val after = adjacent(i + 1)
        return buildList {
            if (before != null && after != null) add(Passage(before, keys[i], after))
            if (before != null) add(Passage(before, keys[i], null))
            if (after != null) add(Passage(null, keys[i], after))
            add(Passage(null, keys[i], null))
        }
    }
    val references = mutableMapOf<Passage, Int>()
    if (repeats) for ((i, hit) in best.withIndex()) {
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
        for (passage in passages(i)) {
            val old = references[passage]
            if (old == null || hit.reliability > (best[old]?.reliability ?: 0.0)) references[passage] = i
        }
    }

    return candidates.mapIndexed { i, row ->
        checkActive()
        val lead = best[i]
        if (lead == null || row.size < 2 || !lead.match.words.validPhrase()) return@mapIndexed row
        val local = if (rhythm) measureRhythm(lead.match.words, signal) else null
        // S06: at most two reference warps. The same source can match multiple
        // passage lengths but contributes once, not as several independent votes.
        val support = if (references.isEmpty()) emptyList() else passages(i)
            .mapNotNull { key -> references[key]?.takeIf { it != i }?.let { it to key } }
            .distinctBy { it.first }.take(2).mapNotNull { (source, key) ->
                val ref = best[source] ?: return@mapNotNull null
                val similarity = compareSinging(ref.match.words, lead.match.words, signal, checkActive)
                    ?: return@mapNotNull null
                val weight = if (key.previous != null || key.next != null) 0.025 else 0.017
                similarity to (weight * ref.reliability)
            }
        if (local == null && support.isEmpty()) return@mapIndexed row

        val evidence = DoubleArray(row.size) { index ->
            val words = row[index].match.words
            if (!words.validPhrase() || abs(words.first().startMs - lead.match.words.first().startMs) > 300 ||
                abs(words.last().endMs - lead.match.words.last().endMs) > 300
            ) return@DoubleArray 0.0
            val transfer = support.maxOfOrNull { (match, weight) -> weight * match.agreement(words) } ?: 0.0
            0.007 * (local?.agreement(words) ?: 0.0) + transfer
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
}

/** E06: a peak train must repeat at a measured lag, not merely land on
 * subdivisions of a hypothetical grid. Prefer the fundamental over a harmonic. */
private fun measuredPulse(peaks: List<Long>): Pulse? {
    if (peaks.size < 4) return null
    val count = ((peaks.last() - peaks.first()) / 10).toInt() + 1
    val attacks = DoubleArray(count)
    for (time in peaks) {
        val centre = ((time - peaks.first()) / 10).toInt()
        for (k in maxOf(0, centre - 5)..minOf(count - 1, centre + 5)) attacks[k] = 1 - abs(k - centre) / 6.0
    }
    var best: Pulse? = null
    for (lag in 22..minOf(88, (count - 1) / 3)) {
        var product = 0.0
        var left = 0.0
        var right = 0.0
        for (i in lag until count) {
            val a = attacks[i - lag]
            val b = attacks[i]
            product += a * b
            left += a * a
            right += b * b
        }
        val correlation = product / sqrt(left * right).coerceAtLeast(1e-9)
        if (correlation < 0.50) continue
        for (k in 0..2) {
            val pulse = Pulse(peaks[k], lag * 10L, correlation)
            val phase = peaks.sumOf { pulse.affinity(it - pulse.origin) } / peaks.size
            val support = phase * correlation
            if (phase >= 0.68 && support > (best?.support ?: 0.0)) best = Pulse(pulse.origin, pulse.period, support)
        }
    }
    return best
}

private class Rhythm(val pulse: Pulse?, val peaks: List<Long>, val rests: List<Long>) {
    fun agreement(words: List<LyricWord>): Double {
        val beat = if (pulse == null) 0.0 else words.sumOf {
            pulse.affinity(it.startMs - pulse.origin)
        } * pulse.support / words.size
        // E07: preserve rubato. Only compare measured inter-attack intervals if
        // there is one distinct attack per syllable; no metronome is assumed.
        var intervals = 0.0
        if (peaks.size >= 3 && peaks.size == words.size) {
            for (i in 1 until words.size) {
                val observed = peaks[i] - peaks[i - 1]
                val proposed = words[i].startMs - words[i - 1].startMs
                intervals += (1 - abs(observed - proposed) / maxOf(60.0, observed * 0.30)).coerceAtLeast(0.0)
            }
            intervals /= words.lastIndex
        }
        // E08: a measured internal rest should fall between sung units. No
        // inferred pause is written into the text or used as a hard boundary.
        val breaks = if (rests.isEmpty()) 0.0 else rests.count { t ->
            words.indices.any { i ->
                i > 0 && words[i].startMs - words[i - 1].endMs >= 70 &&
                    t in words[i - 1].endMs..words[i].startMs
            }
        }.toDouble() / rests.size
        return 0.4 * beat + 0.3 * intervals + 0.3 * breaks
    }
}

private fun measureRhythm(words: List<LyricWord>, signal: GenerationSignal): Rhythm? {
    val peaks = mutableListOf<Long>()
    val rests = mutableListOf<Long>()
    var quiet: Long? = null
    val start = words.first().startMs
    for (ms in start until words.last().endMs step 10) {
        if (signal.activity(ms) < 0.12) {
            if (quiet == null) quiet = ms
        } else if (quiet != null) {
            if (quiet > start && ms - quiet >= 230 && signal.pause(quiet, ms) >= 0.78) {
                rests += (quiet + ms) / 2
            }
            quiet = null
        }
        val onset = signal.onset(ms)
        if (onset < 0.20 || onset < signal.onset(ms - 10) || onset <= signal.onset(ms + 10)) continue
        if (peaks.isEmpty() || ms - peaks.last() >= 160) peaks += ms
        else if (onset > signal.onset(peaks.last())) peaks[peaks.lastIndex] = ms
    }
    return if (peaks.size < 3 && rests.isEmpty()) null else Rhythm(measuredPulse(peaks), peaks, rests)
}

private class Repetition(
    val reference: List<String>,
    val mapped: List<Pair<Double, Double>>,
    val support: Double,
) {
    fun agreement(words: List<LyricWord>): Double {
        if (words.size != reference.size) return 0.0
        // E04: compare fractions of sung time (excluding gaps), not milliseconds.
        val span = words.sumOf { it.endMs - it.startMs }.toDouble()
        val projected = mapped.sumOf { (a, b) -> b - a }
        if (projected <= 0.0) return 0.0
        var sum = 0.0
        for ((i, word) in words.withIndex()) {
            if (lyricKey(word.text) != reference[i]) return 0.0
            val (start, end) = mapped[i]
            val scale = ((end - start) * 0.35).coerceIn(65.0, 180.0)
            val boundary = (abs(word.startMs - start) + abs(word.endMs - end)) / (2 * scale)
            val actual = (word.endMs - word.startMs) / span
            val expected = (end - start) / projected
            val fraction = minOf(actual, expected) / maxOf(actual, expected)
            sum += 0.65 / (1 + boundary * boundary) + 0.35 * fraction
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

    // E02: pitch-free distance. A good melody alone cannot rescue failed audio matching.
    fun distance(i: Int, target: Contour, j: Int): Double =
        0.40 * abs(energy[i] - target.energy[j]) + 0.35 * abs(attack[i] - target.attack[j]) +
            0.25 * abs(voice[i] - target.voice[j])

    // E05: after warping, subtract the median transposition of jointly voiced frames.
    // If pitch is unavailable we rely on timing evidence without claiming melodic support.
    fun melody(target: Contour, projection: DoubleArray): Double {
        val shifts = mutableListOf<Double>()
        for (i in pitch.indices) {
            val j = projection[i].roundToInt()
            if (pitch[i] > 0 && target.pitch[j] > 0 && minOf(voice[i], target.voice[j]) > 0.45) {
                shifts += 12 * log2(target.pitch[j] / pitch[i])
            }
        }
        if (shifts.size < maxOf(5, pitch.size / 4)) return 0.65
        shifts.sort()
        val transpose = shifts[shifts.size / 2]
        val deviation = shifts.sumOf { minOf(6.0, abs(it - transpose)) } / shifts.size
        return (1 - deviation / 3).coerceAtLeast(0.0)
    }
}

/** Banded DTW on a common fractional axis. At most 161 samples per occurrence and at most two warps per row. */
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
    // E03: limit the warp in both relative and absolute time; rounding up
    // would exceed 600 ms for long passages.
    val band = minOf((n - 1) * 0.16, 600 / maxOf(left.step, right.step)).toInt()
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
    val confidence = support * left.melody(right, projection)
    if (confidence <= 0.0) return null
    val mapped = reference.map { map(it.startMs) to map(it.endMs) }
    if (mapped.any { (start, end) -> end <= start }) return null
    return Repetition(reference.map { lyricKey(it.text) }, mapped, confidence)
}
