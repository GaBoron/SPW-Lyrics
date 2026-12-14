package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln1p

private const val TEMPERATURE = 0.08
private const val STATE_LIMIT = 64

/** Relative masses under the retained song lattice, not calibrated MMS or correctness probabilities. */
internal class BoundaryPosterior(
    private val candidates: List<SongCandidate>,
    val probabilities: List<Double>,
    val unresolved: Double,
) {
    /** On the original audio clock, before projection. Missing mass means no boundary was observed. */
    fun boundary(word: Int, end: Boolean): Map<Long, Double> = buildMap {
        for ((i, candidate) in candidates.withIndex()) {
            val segment = candidate.match.words.getOrNull(word) ?: continue
            val time = if (end) segment.endMs else segment.startMs
            if (probabilities[i] > 0) put(time, (get(time) ?: 0.0) + probabilities[i])
        }
    }
}

internal class AlignmentEvidence(val rows: List<List<SongCandidate>>, val posteriors: List<BoundaryPosterior>)

// A skipped row retains the last occupied time. Collapsing all skipped states into one
// would admit illegal overlaps. Only the immediately preceding row pays transition costs.
private data class State(val phrase: Phrase?, val end: Long)
private class Mass(var forward: Double, var backward: Double = Double.NEGATIVE_INFINITY)

private fun sumLog(a: Double, b: Double): Double {
    if (a == Double.NEGATIVE_INFINITY) return b
    if (b == Double.NEGATIVE_INFINITY) return a
    return maxOf(a, b) + ln1p(exp(-abs(a - b)))
}

/**
 * Sum-product on the same feasible rigid translations as solveSongPath. Track the earliest
 * feasible end of each prefix, not every millisecond placement: otherwise a phrase with
 * extra slack would receive extra votes. Recompute arcs on the reverse pass to bound memory.
 */
private fun voiceMarginals(
    phrases: List<List<Phrase>>,
    signal: GenerationSignal?,
    checkActive: () -> Unit,
): List<Map<Phrase?, Double>> {
    // Once all remaining choices start later, a skipped prefix's end cannot affect feasibility.
    val earliest = LongArray(phrases.size + 1) { Long.MAX_VALUE }
    for (i in phrases.indices.reversed()) {
        earliest[i] = minOf(earliest[i + 1], phrases[i].minOfOrNull { it.earliest } ?: Long.MAX_VALUE)
    }
    fun traverse(i: Int, previous: State, visit: (State, Double) -> Unit) {
        visit(State(null, if (previous.end <= earliest[i + 1]) 0 else previous.end), 0.0)
        for (phrase in phrases[i]) {
            val start = maxOf(previous.end, phrase.earliest)
            if (start > phrase.latest) continue
            val cost = previous.phrase?.let { phrase.transitionCost(it, signal) } ?: 0.0
            visit(State(phrase, start + phrase.length), (phrase.reward - cost) / TEMPERATURE)
        }
    }

    val layers = mutableListOf(mapOf(State(null, 0) to Mass(0.0)))
    for (i in phrases.indices) {
        checkActive()
        val layer = mutableMapOf<State, Mass>()
        for ((previous, mass) in layers.last()) traverse(i, previous) { state, weight ->
            val next = layer.getOrPut(state) { Mass(Double.NEGATIVE_INFINITY) }
            next.forward = sumLog(next.forward, mass.forward + weight)
        }
        // Exact on retained states. Dense, heavily-overlapping rows may need pruning;
        // preserve the earliest feasible prefix per choice, including the all-skip path.
        layers += if (layer.size <= STATE_LIMIT) layer else {
            val keep = layer.keys.groupBy { it.phrase }.values.map { group -> group.minBy { it.end } }.toMutableSet()
            for (entry in layer.entries.sortedByDescending { it.value.forward }) {
                if (keep.size >= STATE_LIMIT) break
                keep += entry.key
            }
            layer.filterKeys { it in keep }
        }
    }

    layers.last().values.forEach { it.backward = 0.0 }
    val result = MutableList<Map<Phrase?, Double>>(phrases.size) { emptyMap() }
    for (i in phrases.indices.reversed()) {
        checkActive()
        val next = layers[i + 1]
        val totals = mutableMapOf<Phrase?, Double>()
        var normalizer = Double.NEGATIVE_INFINITY
        for ((state, mass) in next) {
            val joint = mass.forward + mass.backward
            normalizer = sumLog(normalizer, joint)
            totals[state.phrase] = sumLog(totals[state.phrase] ?: Double.NEGATIVE_INFINITY, joint)
        }
        result[i] = totals.mapValues { exp(it.value - normalizer) }
        for ((state, mass) in layers[i]) traverse(i, state) { target, weight ->
            val suffix = next[target] ?: return@traverse
            mass.backward = sumLog(mass.backward, weight + suffix.backward)
        }
    }
    return result
}

private fun boundaryDistance(a: List<LyricWord>, b: List<LyricWord>): Double {
    if (a.size != b.size) return 1.0
    var worst = 0L
    for (i in a.indices) {
        if (a[i].text != b[i].text) return 1.0
        worst = maxOf(worst, abs(a[i].startMs - b[i].startMs), abs(a[i].endMs - b[i].endMs))
    }
    // Ignore sub-frame jitter. A disputed internal boundary matters even if both phrase edges agree.
    return ((worst - 20) / 160.0).coerceIn(0.0, 1.0)
}

private fun SongCandidate.signalDispute(signal: GenerationSignal?): Double {
    if (signal == null) return 0.0
    // Silence is weak contrary evidence, not a veto. Treat a short isolated consonant with
    // onset evidence differently from an artefact; an unreliable stream has less say.
    return match.words.map { word ->
        val middle = (word.startMs + word.endMs) / 2
        val edge = maxOf(signal.onset(word.startMs), signal.offset(word.endMs))
        val silent = signal.pause(word.startMs, word.endMs)
        signal.reliability(middle) * silent * (1 - edge)
    }.average()
}

/**
 * Fuse correlated diagnostics as a single bounded discount on reliability. Scores stay
 * unchanged: the path solver already accounts for acoustic evidence and timing costs.
 */
internal fun estimateUncertainty(
    targets: List<AlignmentTarget>,
    candidates: List<List<SongCandidate>>,
    duration: Long,
    timing: SongTimeMap,
    checkActive: () -> Unit = {},
    signal: GenerationSignal? = null,
    windowCounts: List<Int>? = null,
): AlignmentEvidence {
    require(duration > 0 && candidates.size == targets.size)
    require(windowCounts == null || windowCounts.size == targets.size)
    val pool = targets.mapIndexed { i, line ->
        checkActive()
        candidates[i].filter { it.reliability >= 0.15 && it.validFor(line, duration) }.sortedByDescending { it.score }
            .map { Phrase(i, it, timing.map(line.startMs), timing.map(line.endMs), line, duration, timing.useTimePriors) }
            .filter { it.latest >= it.earliest && it.reward > 0 }
    }
    // Keep alternatives for agreement checks, but never let a repeated decode of the
    // same boundaries multiply that hypothesis's mass.
    val paths = pool.map { row ->
        val retained = row.firstOrNull { it.candidate.incumbent }
        row.distinctBy { it.candidate.match.words }
            .takePreserving(8) { it.candidate.match.words == retained?.candidate?.match?.words }
    }
    val masses = MutableList<Map<Phrase?, Double>>(targets.size) { emptyMap() }
    for (voice in targets.indices.groupBy { targets[it].voice }.values) {
        val weights = voiceMarginals(voice.map(paths::get), signal, checkActive)
        voice.forEachIndexed { j, i -> masses[i] = weights[j] }
    }

    val posteriors = mutableListOf<BoundaryPosterior>()
    val rows = paths.mapIndexed { i, row ->
        checkActive()
        val votes = masses[i]
        val pending = votes.getValue(null)
        val windows = pool[i].groupBy { it.candidate.window }
        val count = maxOf(windows.size, windowCounts?.get(i) ?: 0)
        val alternatives = pool[i].distinctBy { it.candidate.match.readings }
        val revised = row.map { phrase ->
            val candidate = phrase.candidate
            fun distance(other: Phrase) = boundaryDistance(candidate.match.words, other.candidate.match.words)
            val mass = votes.getValue(phrase)
            // Estimate the expected boundary displacement and the gap to the most competitive
            // incompatible path. Coincident edges are not ambiguous simply because readings differ.
            var spread = pending
            var competitor = pending
            for (other in row) {
                if (other === phrase) continue
                val conflict = votes.getValue(other) * distance(other)
                spread += conflict
                competitor = maxOf(competitor, conflict)
            }
            val nearTie = minOf(1.0, competitor / maxOf(mass, 1e-9))
            val agreement = if (count < 2) null else {
                // Equal vote per window, not per path. A retry with no viable hit counts as
                // a disagreement, not as an independent confirmation of the first result.
                val support = windows.values.sumOf { hypotheses ->
                    val best = hypotheses.first().candidate.score
                    hypotheses.maxOf { other ->
                        (1 - distance(other)) * exp((other.candidate.score - best) / TEMPERATURE)
                    }
                }
                (support / count).coerceIn(0.0, 1.0)
            }
            val readingDispute = alternatives.maxOf { other ->
                if (other.candidate.match.readings == candidate.match.readings) 0.0
                else distance(other) * exp(minOf(0.0, other.candidate.score - candidate.score) / TEMPERATURE)
            }
            val dispute = maxOf(spread, 0.75 * nearTie, 1 - (agreement ?: 1.0),
                0.55 * readingDispute, 0.25 * candidate.signalDispute(signal)).coerceIn(0.0, 1.0)
            candidate.copy(reliability = candidate.reliability * (1 - 0.55 * dispute), windowAgreement = agreement,
                incumbent = candidate.incumbent || pool[i].any {
                    it.candidate.incumbent && it.candidate.match.words == candidate.match.words
                })
        }
        posteriors += BoundaryPosterior(revised, row.map { votes.getValue(it) }, pending)
        revised
    }
    return AlignmentEvidence(rows, posteriors)
}
