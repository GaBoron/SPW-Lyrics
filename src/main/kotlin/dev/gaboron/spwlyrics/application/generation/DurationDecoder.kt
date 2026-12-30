package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round

/**
 * MMS frequently prefers blank to every other label, even on a clearly sung word. Keep
 * the raw model likelihood for search, but score a peak by both its absolute log probability
 * and its contrast with the strongest nonblank. The two decoders share this support test:
 * flat blank-only frames and an absent letter in a clean tensor cannot anchor a word.
 */
internal class LabelEvidence(
    frames: Array<FloatArray>, blank: Int, labels: Collection<Int>,
) {
    private val strongest = DoubleArray(frames.size) { t -> labels.maxOf { frames[t][it].toDouble() } }
    private val threshold = DoubleArray(frames.size) { t ->
        val average = labels.sumOf { frames[t][it].toDouble() } / labels.size
        // Two plausible nonblanks can peak together in a fast transition. When one wins
        // decisively, the weaker one still needs clear separation from the remaining labels.
        val floor = (strongest[t] - 3.5).coerceIn(average + 0.5, average + 1.5)
        maxOf(-7.5, minOf(floor, frames[t][blank] + 0.01))
    }

    fun supports(t: Int, raw: Double) = raw >= threshold[t]
    fun peak(t: Int, raw: Double) = raw - 0.5 * strongest[t].coerceAtMost(0.0)
    fun confidence(logMean: Double) = exp(0.20 * logMean.coerceIn(-12.0, 0.0))
}

internal fun frameTimes(startMs: Long, durationMs: Double, count: Int): LongArray {
    // MMS: 400-sample receptive field, 320-sample step. Use centre midpoints in
    // original 16 kHz time; other tensor layouts use the actual supplied window.
    val mms = (durationMs * 16).toLong().let { it >= 400 && 1 + (it - 400) / 320 == count.toLong() }
    return LongArray(count + 1) { t ->
        startMs + round(if (mms && t in 1 until count) 2.5 + 20.0 * t else durationMs * t / count).toLong()
    }
}

private const val KEEP = 5
private const val BEAM_MARGIN = 6.0

/** A traceback link is allocated only at a display-unit boundary. Internal CTC timing is not text. */
private class Segment(val previous: Segment?, val reading: String, val from: Int, val until: Int)

private data class Path(
    val score: Double = 0.0,
    val tail: Segment? = null,
    val lastId: Int = -1,
    val wordStart: Int = 0,
    val phoneStart: Int = 0,
    val holding: Boolean = false,
    val missing: Boolean = false,
    val peak: Double = Double.NEGATIVE_INFINITY,
    val supported: Boolean = false,
    val unitGain: Double = 0.0,
    val logSum: Double = 0.0,
    val phones: Int = 0,
    val rate: Double = 1.0,
    val nucleusMs: Long = 0,
    val voicedMs: Long = 0,
)

/** Keep distinct ages while a phoneme is active, then merge acoustically equivalent traces. */
private class Beam(private val margin: Double = BEAM_MARGIN) : ArrayList<Path>(KEEP + 1) {
    fun accepts(score: Double) = isEmpty() ||
        score >= first().score - margin && (size < KEEP || score > last().score)

    fun offer(path: Path) {
        if (!accepts(path.score)) return
        var at = 0
        for (i in indices) {
            val p = this[i]
            if (p.score >= path.score) at++
            if (p.missing == path.missing && p.tail === path.tail && p.wordStart == path.wordStart &&
                p.phoneStart == path.phoneStart && p.lastId == path.lastId && p.holding == path.holding) {
                if (p.score >= path.score) return
                removeAt(i)
                break
            }
        }
        if (at == KEEP) return
        add(at, path)
        while (size > KEEP || last().score < first().score - margin) removeAt(lastIndex)
    }
}

/** Duration priors are coarse classes on MMS spellings, not a claim that letters are IPA. */
internal enum class Dwell(val usualMs: Int, private val tailMs: Int, private val slope: Double) {
    VOWEL(110, 350, .001),
    RESONANT(75, 150, .005),
    FRICATIVE(60, 115, .008),
    STOP(40, 80, .012),
    JOIN(20, 40, .015);

    fun continuation(before: Double, after: Double, support: Double): Double {
        val excess = (after - tailMs).coerceAtLeast(0.0) - (before - tailMs).coerceAtLeast(0.0)
        return excess * slope * if (this == VOWEL) 1 - support else 1.0
    }

    companion object {
        fun of(symbol: Char) = when (symbol) {
            in "aeiouy" -> VOWEL
            in "lmnrw" -> RESONANT
            in "fhszvx" -> FRICATIVE
            '\'' -> JOIN
            else -> STOP
        }
    }
}

/**
 * Very short notes are suspicious only relative to local tempo. The internal ratio is
 * measured on aligned dwell frames, not on intervening gaps. Neither bonus nor penalty
 * can require even spacing, or move a sustained vowel just to match a previous note.
 */
internal class SyllableShape(spelling: String, kinds: Map<Char, Dwell> = emptyMap()) {
    val expectedMs = spelling.sumOf { (kinds[it] ?: Dwell.of(it)).usualMs }.toDouble()
    private val vowelShare = spelling.count { (kinds[it] ?: Dwell.of(it)) == Dwell.VOWEL } * Dwell.VOWEL.usualMs / expectedMs

    fun cost(spanMs: Long, voicedMs: Long, nucleusMs: Long, scale: Double, gain: Double): Double {
        val relative = spanMs / (expectedMs * scale)
        val compressed = (1 - relative / 0.42).coerceAtLeast(0.0)
        val imbalance = if (vowelShare in 0.01..0.99 && voicedMs > 0) {
            (0.75 * vowelShare - nucleusMs.toDouble() / voicedMs).coerceAtLeast(0.0)
        } else 0.0
        return (0.8 * compressed + 1.4 * imbalance) / (1 + gain / 3)
    }
}

/** Reattacks after a blank can be an extra performance of the same sound. Only discount
 * their insertion cost; they do not create text, require a repeat, or extend a word. */
internal fun repeatAttacks(labels: IntArray, blank: Int, times: LongArray): BooleanArray {
    var previous = blank
    var last = -1
    val repeated = BooleanArray(labels.size)
    for ((t, id) in labels.withIndex()) {
        if (id == blank) continue
        if (id == previous && t > 0) {
            repeated[t] = if (labels[t - 1] == id) repeated[t - 1]
            else times[t] - times[last + 1] <= 420
        }
        previous = id
        last = t
    }
    return repeated
}

/**
 * Segmental search over romanized MMS labels, not IPA. States retain elapsed dwell time. A
 * continuation pays the difference of two duration potentials, so the telescoping sum charges
 * one duration cost per segment, not a fixed geometric self-loop penalty. A sustained vowel may
 * release into blank frames supported by the selected vocal signal without emitting a new symbol.
 */
internal fun decodePronunciations(
    frames: Array<FloatArray>,
    blank: Int,
    letters: Map<Char, Int>,
    units: List<AlignmentUnit>,
    startMs: Long,
    durationMs: Double,
    expectedOnsetMs: Long?,
    checkActive: () -> Unit = {},
    signal: GenerationSignal? = null,
    tempoScale: Double = 1.0,
    useVariants: Boolean = true,
    useDuration: Boolean = true,
    phones: PhoneEvidence? = null,
    completeLine: Boolean = false,
): List<AcousticMatch> {
    checkActive()
    if (frames.isEmpty() || units.isEmpty() || units.size > frames.size || frames.size > (if (phones == null) 1_600 else 2_800)) return emptyList()
    val width = frames.first().size
    require(blank in 0 until width && frames.all { row -> row.size == width && row.all { it.isFinite() } }) {
        "对齐模型输出与词表不匹配。"
    }
    require(durationMs.isFinite() && durationMs > 0 && tempoScale.isFinite()) { "对齐音频时间无效。" }
    if (units.any { it.reading.isEmpty() || it.reading.length > frames.size * 2 }) return emptyList()
    val graph = phones?.graph ?: units.indices.map { i ->
        val alternatives = if (useVariants) pronunciationEdges(units, i)
        else listOf(ReadingEdge(units[i].reading, 0.0))
        alternatives.filter { edge ->
            edge.spelling.all { c -> letters[c]?.let { it != blank && it in 0 until width } == true }
        }
    }
    // Explicit resource guard. A partial word or a partial path is never published as a solution.
    if (graph.any { it.isEmpty() } || graph.sumOf { edges -> edges.sumOf { it.spelling.length.toLong() } } *
        frames.size > 1_200_000L) return emptyList()
    val search = DurationSearch(frames, blank, startMs, durationMs, expectedOnsetMs, checkActive, signal, useDuration,
        LabelEvidence(frames, blank, letters.values.filter { it in 0 until width && it != blank }), phones, completeLine)
    var current = Array(frames.size + 1) { Beam() }
    var next = Array(frames.size + 1) { Beam() }
    current[0].offer(Path(rate = tempoScale.coerceIn(0.65, 1.6)))
    for ((i, edges) in graph.withIndex()) {
        checkActive()
        for (beam in next) beam.clear()
        // An epsilon edge represents an unsung unit. It competes for the whole line, but a winning
        // skip sends the source line to review instead of removing text or inventing word times.
        val skipCost = 2.5 + 5.5 * edges.minOf { it.spelling.length }
        if (!completeLine) for (t in current.indices) {
            val p = current[t].firstOrNull() ?: continue
            next[t].offer(p.copy(score = p.score - skipCost, missing = true))
        }
        for (edge in edges) {
            var layer = current
            for ((position, symbol) in edge.spelling.withIndex()) {
                layer = search.advance(
                    layer, letters.getValue(symbol), phones?.kinds?.get(symbol) ?: Dwell.of(symbol), position == 0,
                    units.getOrNull(i - 1), edge.penalty,
                )
            }
            search.finish(layer, next, edge.spelling)
        }
        val previous = current
        current = next
        next = previous
    }
    return search.results(current, units)
}

private class DurationSearch(
    private val frames: Array<FloatArray>,
    private val blank: Int,
    startMs: Long,
    durationMs: Double,
    expectedOnsetMs: Long?,
    private val checkActive: () -> Unit,
    signal: GenerationSignal?,
    private val useDuration: Boolean,
    private val evidence: LabelEvidence,
    private val phones: PhoneEvidence?,
    private val completeLine: Boolean,
) {
    private val ms = phones?.times ?: frameTimes(startMs, durationMs, frames.size)
    private val onset = DoubleArray(frames.size) { signal?.onset(ms[it]) ?: 0.0 }
    private val release = DoubleArray(frames.size + 1) { signal?.offset(ms[it]) ?: 0.0 }
    private val sustain = DoubleArray(frames.size) {
        val time = (ms[it] + ms[it + 1]) / 2
        if (signal == null) 0.0 else signal.voicing(time) * signal.activity(time) * signal.reliability(time)
    }
    private val prior = DoubleArray(frames.size) {
        if (expectedOnsetMs == null) 0.0 else ((abs(ms[it].toDouble() - expectedOnsetMs) - 120) / 400).coerceIn(0.0, 3.0)
    }
    // Subtract one common background path from every score. A gap can emit a blank or an
    // untranscribed label (including a repetition) at a bounded cost; no extra display tokens.
    private val peakId = IntArray(frames.size) { t -> frames[t].indices.maxBy { frames[t][it] } }
    private val repeated = repeatAttacks(peakId, blank, ms)
    private val margin = DoubleArray(frames.size) { t ->
        val best = peakId[t]
        var rival = Float.NEGATIVE_INFINITY
        for (id in frames[t].indices) if (id != best) rival = maxOf(rival, frames[t][id])
        // Keep close alternatives in ambiguous regions, prune dominated ages sooner at clear peaks.
        BEAM_MARGIN - ((frames[t][best] - rival - 2.0) * 0.2).coerceIn(0.0, 1.5)
    }
    private val background = DoubleArray(frames.size) { t ->
        val silence = frames[t][blank].toDouble()
        val best = frames[t][peakId[t]].toDouble()
        maxOf(silence, best - minOf(5.0, 1.4 + 0.35 * (best - silence)))
    }

    // A spelling only reads the previous phone layer. Keep both layers separate from
    // the word beams, which must survive until every alternative spelling has finished.
    private fun phoneLayer() = Array(frames.size + 1) { Beam(if (it == 0) BEAM_MARGIN else margin[it - 1]) }
    private val firstLayer = phoneLayer()
    private val secondLayer by lazy(LazyThreadSafetyMode.NONE) { phoneLayer() }

    fun advance(
        input: Array<Beam>, id: Int, kind: Dwell, first: Boolean, previous: AlignmentUnit?, penalty: Double,
    ): Array<Beam> {
        val vowel = kind == Dwell.VOWEL
        val output = if (input === firstLayer) secondLayer else firstLayer
        val gapRate = when {
            !useDuration -> 0.0
            !first -> 0.05
            previous == null || previous.phraseBreak -> 0.0
            previous.pauseAfter -> 0.005
            else -> 0.012
        }
        val waiting = Beam()
        // All waiting prefixes pay the same gap tariff. Store scores in a common offset
        // coordinate so a long pause does not copy the entire waiting beam at every frame.
        var toll = 0.0
        for (t in frames.indices) {
            if (t % 128 == 0) checkActive()
            val duration = ms[t + 1] - ms[t]
            val raw = frames[t][id].toDouble()
            // Reduced consonants may be nearly absent from the tensor. A second pass
            // caps their cost, but every display unit still needs an actual supported phone.
            val gain = if (completeLine) maxOf(-3.0, raw - background[t]) else raw - background[t]
            val acousticPeak = evidence.peak(t, raw)
            val peak = if (completeLine) maxOf(-5.0, acousticPeak) else acousticPeak
            val supported = evidence.supports(t, raw) &&
                (!completeLine || raw > frames[t][blank] && raw >= frames[t][peakId[t]] - 3.5)
            val entering = if (t == 0) 0.0 else (raw - frames[t - 1][id]).coerceIn(-4.0, 4.0) * 0.035
            val next = output[t + 1]
            // Slot zero is always empty. Clear each later slot before its first write.
            next.clear()
            // Waiting paths have consumed at least one intervening frame. Equal adjacent CTC
            // labels may not transition directly; they need a blank (or a different filler).
            // Prune uncompetitive starts against the local blank/filler path, not an absolute
            // probability. Keep weak local maxima too: a rare consonant may only have one.
            val localPeak = (t == 0 || raw > frames[t - 1][id]) &&
                (t == frames.lastIndex || raw > frames[t + 1][id])
            if (gain >= -BEAM_MARGIN || localPeak) for (source in 0..1) {
                val entries = if (source == 0) input[t] else waiting
                for (index in entries.indices) {
                    val p = entries[index]
                    if (source == 0 && p.lastId == id && phones == null) continue
                    val startCost = if (!first) 0.0 else penalty + (if (p.tail == null) prior[t] else 0.0) - 0.45 * onset[t]
                    val separation = if (source == 1) toll else 0.0
                    val score = p.score + gain + entering + boundary(t) - startCost - separation
                    if (!next.accepts(score)) continue
                    next.offer(p.copy(
                        score = score, lastId = id,
                        phoneStart = t, wordStart = if (first) t else p.wordStart,
                        peak = peak, holding = false, supported = supported || !first && p.supported,
                        unitGain = if (first) gain else p.unitGain + gain,
                        nucleusMs = (if (first) 0L else p.nucleusMs) + if (vowel) duration else 0L,
                        voicedMs = (if (first) 0L else p.voicedMs) + duration,
                        logSum = if (first) p.logSum else p.logSum + p.peak, phones = p.phones + 1,
                    ))
                }
            }
            val active = output[t]
            for (index in active.indices) {
                val p = active[index]
                val elapsed = (ms[t] - ms[p.phoneStart]) / p.rate
                val after = (ms[t + 1] - ms[p.phoneStart]) / p.rate
                val durationCost = if (useDuration) kind.continuation(elapsed, after, sustain[t]) else 0.0
                val score = p.score + gain - durationCost - (phones?.edges?.get(t) ?: 0.0)
                if (!p.holding && gain >= -BEAM_MARGIN && next.accepts(score)) next.offer(p.copy(
                    score = score, peak = maxOf(p.peak, peak), supported = supported || p.supported,
                    unitGain = p.unitGain + gain,
                    nucleusMs = p.nucleusMs + if (vowel) duration else 0L, voicedMs = p.voicedMs + duration,
                ))
                if (useDuration && vowel && sustain[t] > 0.35 && background[t] == frames[t][blank].toDouble()) {
                    val support = 0.12 * sustain[t] - 0.35 * onset[t] - 0.4 * release[t]
                    val held = p.score + support - durationCost
                    if (next.accepts(held)) next.offer(p.copy(
                        score = held, holding = true, nucleusMs = p.nucleusMs + duration, voicedMs = p.voicedMs + duration,
                    ))
                }
            }

            // A pause inside a spelling is less likely than between words. Strong nonblank
            // events in such gaps are particularly suspect. No minimum or maximum gap is imposed.
            val insertion = when {
                background[t] <= frames[t][blank] -> 0.0
                repeated[t] -> 0.8
                else -> 3.0
            }
            val cost = gapRate * (duration / 20.0) * (1 + 2 * sustain[t] + insertion)
            val incoming = input[t]
            for (index in incoming.indices) {
                val p = incoming[index]
                val same = p.lastId == id
                val blankCost = if (same && raw >= background[t]) background[t] - frames[t][blank] else 0.0
                val adjusted = p.score + toll - blankCost
                if (waiting.accepts(adjusted)) waiting.offer(if (adjusted == p.score) p else p.copy(score = adjusted))
            }
            toll += cost
        }
        return output
    }

    private fun boundary(t: Int): Double {
        val probability = phones?.edges?.getOrNull(t) ?: return 0.0
        return (probability - 0.5) * 1.6
    }

    fun finish(input: Array<Beam>, output: Array<Beam>, spelling: String) {
        val shape = SyllableShape(spelling, phones?.kinds.orEmpty())
        for (t in 1..frames.size) {
            val entries = input[t]
            for (index in entries.indices) {
                val p = entries[index]
                val span = ms[t] - ms[p.wordStart]
                if (span <= 0 || !p.supported || p.unitGain < -7.5 * spelling.length) continue
                val ending = if (t == frames.size || p.holding) 0.0
                else (frames[t - 1][p.lastId] - frames[t][p.lastId]).toDouble().coerceIn(-4.0, 4.0) * 0.035
                val durationCost = if (useDuration) {
                    shape.cost(span, p.voicedMs, p.nucleusMs, p.rate, p.unitGain.coerceAtLeast(0.0))
                } else 0.0
                // Do not teach the next syllable the duration of a silence or a held note.
                val ratio = p.voicedMs / shape.expectedMs
                val rate = if (useDuration && p.unitGain > 1.5 && ratio in 0.35..2.0 && p.voicedMs >= span * 0.5) {
                    (0.8 * p.rate + 0.2 * ratio).coerceIn(0.65, 1.6)
                } else p.rate
                val score = p.score + ending + 0.5 * boundary(t) + 0.45 * release[t] - durationCost
                if (!output[t].accepts(score)) continue
                output[t].offer(p.copy(
                    tail = Segment(p.tail, spelling, p.wordStart, t), score = score,
                    logSum = p.logSum + p.peak, rate = rate, holding = false,
                ))
            }
        }
    }

    fun results(ends: Array<Beam>, units: List<AlignmentUnit>): List<AcousticMatch> {
        // Each beam is already ordered. Filter by the global margin before sorting,
        // preserving frame order for ties and keeping missing paths in the competition.
        val bestScore = ends.maxOf { it.firstOrNull()?.score ?: Double.NEGATIVE_INFINITY }
        if (bestScore.isNaN()) return emptyList()
        val candidates = ArrayList<Path>()
        for (beam in ends) {
            for (index in beam.indices) {
                val path = beam[index]
                if (path.score < bestScore - BEAM_MARGIN) break
                candidates.add(path)
            }
        }
        candidates.sortByDescending { it.score }
        val best = candidates.firstOrNull() ?: return emptyList()
        if (best.missing) return emptyList()
        val pauses = units.map { it.pauseAfter }
        val result = mutableListOf<AcousticMatch>()
        for (p in candidates) {
            if (!p.missing) {
                val path = generateSequence(p.tail) { it.previous }.toList().asReversed()
                val words = path.mapIndexed { i, s -> LyricWord(ms[s.from], ms[s.until], units[i].text) }
                val readings = path.map { it.reading }
                if (result.none { it.words == words && it.readings == readings }) {
                    val confidence = evidence.confidence(p.logSum / p.phones)
                    val loss = (best.score - p.score) / BEAM_MARGIN
                    result += AcousticMatch(words, pauses, round(1000 * confidence) / 10, readings,
                        (1 - confidence + 0.5 * loss).coerceIn(0.0, 1.0))
                }
            }
            if (result.size == KEEP) break
        }
        return result
    }
}
