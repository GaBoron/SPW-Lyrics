package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.roundToLong

/** Normalized evidence and its stability. Neither is a calibrated posterior. */
internal data class SongCandidate(
    val match: AcousticMatch,
    val score: Double,
    val reliability: Double,
    val window: Int = 0,
    val windowAgreement: Double? = null,
    val incumbent: Boolean = false,
)

/** Reserve one beam slot for a previously feasible path during local refinement. */
internal fun <T> List<T>.takePreserving(limit: Int, preserve: (T) -> Boolean): List<T> {
    if (size <= limit) return this
    val reserved = indexOfFirst(preserve)
    return if (reserved < limit) take(limit) else take(limit - 1) + this[reserved]
}

internal fun SongCandidate.validFor(line: AlignmentTarget, duration: Long): Boolean {
    if (score !in 0.0..1.0 || reliability !in 0.0..1.0 || match.words.isEmpty()) return false
    var cursor = 0L
    var offset = 0
    for (word in match.words) {
        if (word.startMs < cursor || word.endMs <= word.startMs || word.endMs > duration) return false
        if (word.text.isEmpty() || !line.text.startsWith(word.text, offset)) return false
        cursor = word.endMs
        offset += word.text.length
    }
    return offset == line.text.length
}

/** Piecewise lyric-to-audio prior. Only observations are fitted; word times are never warped. */
internal class SongTimeMap private constructor(
    private val times: LongArray,
    private val offsets: DoubleArray,
    private val duration: Long,
    val useTimePriors: Boolean = true,
) {
    fun map(ms: Long): Long {
        val index = times.binarySearch(ms)
        val right = -index - 1
        val bias = when {
            index >= 0 -> offsets[index]
            right == 0 -> offsets.first()
            right == times.size -> offsets.last()
            else -> {
                val fraction = (ms - times[right - 1]).toDouble() / (times[right] - times[right - 1])
                offsets[right - 1] + fraction * (offsets[right] - offsets[right - 1])
            }
        }
        return (ms + bias).roundToLong().coerceIn(0, duration)
    }

    companion object {
        fun fit(
            targets: List<AlignmentTarget>,
            candidates: List<List<SongCandidate>>,
            duration: Long,
            fallbackOffset: Long = 0,
            useTimePriors: Boolean = true,
        ): SongTimeMap {
            require(targets.size == candidates.size && duration > 0)
            if (!useTimePriors) return SongTimeMap(longArrayOf(0), doubleArrayOf(0.0), duration, false)
            // Simultaneous parts and near-duplicate decodes get one vote per source time.
            val observations = sortedMapOf<Long, MutableList<Double>>()
            for ((i, line) in targets.withIndex()) {
                val row = candidates[i].filter {
                    it.validFor(line, duration) && it.match.words.first().startMs >= line.lowerBoundMs &&
                        it.match.words.last().endMs <= line.upperBoundMs
                }
                val best = row.maxByOrNull { it.score } ?: continue
                if (best.reliability < 0.70 || best.score < 0.60) continue
                // Single-window evidence is legitimate. A competing window which actually
                // disagrees must not teach the time prior, even if one decode is confident.
                if (best.windowAgreement != null && best.windowAgreement !in 0.65..1.0) continue
                val start = best.match.words.first().startMs
                if (row.any { best.score - it.score < 0.04 && abs(it.match.words.first().startMs - start) > 250 }) continue
                observations.getOrPut(line.startMs) { mutableListOf() } += start.toDouble() - line.startMs
            }
            fun constant(shift: Double) = SongTimeMap(longArrayOf(0), doubleArrayOf(shift), duration)
            val votes = observations.mapNotNull { (time, shifts) ->
                val centre = shifts.median()
                // A duet may report two incompatible onsets. Do not learn their midpoint.
                val close = shifts.filter { abs(it - centre) <= 120 }
                if (close.size * 2 <= shifts.size) null else Anchor(time, close.median())
            }
            if (votes.size < 3) return constant(fallbackOffset.toDouble())

            // D03/F07: remove local residual outliers before refitting, not just after
            // interpolation. The robust scale grows with natural variation in this song.
            val anchors = votes.filterIndexed { i, vote ->
                val local = fitAt(votes, i)
                abs(vote.shift - local.shift) <= maxOf(180.0, 3.5 * 1.4826 * local.mad)
            }
            if (anchors.size < 2) return constant(fallbackOffset.toDouble())
            if (anchors.size < 5) return constant(anchors.map { it.shift }.median())
            val x = LongArray(anchors.size) { anchors[it].time }
            val fitted = DoubleArray(x.size) { fitAt(anchors, it).shift }
            // Enforce a monotone map across changes of local neighbourhood. Average
            // the two directional fits to avoid privileging the start or the end.
            val reverse = fitted.copyOf()
            for (i in 1..x.lastIndex) {
                val bound = (x[i] - x[i - 1]) * 0.2
                fitted[i] = fitted[i].coerceIn(fitted[i - 1] - bound, fitted[i - 1] + bound)
            }
            for (i in x.lastIndex - 1 downTo 0) {
                val bound = (x[i + 1] - x[i]) * 0.2
                reverse[i] = reverse[i].coerceIn(reverse[i + 1] - bound, reverse[i + 1] + bound)
            }
            return SongTimeMap(x, DoubleArray(x.size) { (fitted[it] + reverse[it]) / 2 }, duration)
        }

        private data class Anchor(val time: Long, val shift: Double)
        private data class Estimate(val shift: Double, val mad: Double)

        // D04/D05/D07: local Theil–Sen slope and intercept from neighbours on both
        // sides. Fewer than five distinct times support an offset, not a speed estimate.
        private fun fitAt(anchors: List<Anchor>, i: Int): Estimate {
            val width = minOf(anchors.size, 7)
            val first = (i - width / 2).coerceIn(0, anchors.size - width)
            val window = anchors.subList(first, first + width)
            val slope = if (width < 5) 0.0 else {
                val slopes = mutableListOf<Double>()
                for (a in window.indices) for (b in a + 1..window.lastIndex) {
                    slopes += (window[b].shift - window[a].shift) / (window[b].time - window[a].time)
                }
                slopes.median().coerceIn(-0.2, 0.2)
            }
            val projections = window.map { it.shift + slope * (anchors[i].time - it.time) }
            val centre = projections.median()
            return Estimate(centre, projections.map { abs(it - centre) }.median())
        }

        private fun List<Double>.median(): Double {
            val ordered = sorted()
            return (ordered[(size - 1) / 2] + ordered[size / 2]) / 2
        }
    }
}

internal class Phrase(
    val index: Int,
    val candidate: SongCandidate,
    val expectedStart: Long,
    val expectedEnd: Long,
    line: AlignmentTarget,
    duration: Long,
    private val useTimePriors: Boolean = true,
) {
    private val explicitEnd = line.explicitEnd
    val start = candidate.match.words.first().startMs
    val end = candidate.match.words.last().endMs
    val length = end - start
    // At most two 20 ms decoder frames of placement uncertainty. A phrase can
    // translate within this box but cannot lose a single millisecond of singing.
    private val slack = minOf(40L, length / 4)
    val earliest = maxOf(0, line.lowerBoundMs, start - slack)
    val latest = minOf(duration - length, line.upperBoundMs - length, start + slack)

    // Relative to abstaining (zero). A bounded time prior may break a near tie,
    // never veto a clearly superior acoustic match. Early release is normal.
    val reward: Double = if (!useTimePriors) candidate.score - 0.30 else {
        val drift = (abs(start - expectedStart) - 100).coerceAtLeast(0)
        val overrun = (end - expectedEnd - 200).coerceAtLeast(0)
        // D02: next-line and fallback times are ceilings, not observed releases.
        val early = if (explicitEnd) (expectedEnd - end - 250).coerceAtLeast(0) else 0L
        val penalty = minOf(1.0, (drift + 0.5 * overrun + 0.25 * early) / 900)
        candidate.score - 0.30 - (0.18 - 0.10 * candidate.reliability) * penalty
    }

    fun transitionCost(previous: Phrase, signal: GenerationSignal?): Double {
        val gap = start - previous.end
        val correction = 0.06 * (-gap).coerceAtLeast(0) / 80.0
        if (!useTimePriors) return correction
        val drift = abs((start - expectedStart) - (previous.start - previous.expectedStart))
        // D09: an inferred endpoint often coincides with the next onset. Only count
        // silence in its lead-in if acoustic support for a break is available.
        val pauseStart = if (previous.explicitEnd || signal == null) previous.expectedEnd
            else maxOf(previous.expectedStart, minOf(previous.expectedEnd, expectedStart - 300))
        val pause = (expectedStart - pauseStart).coerceAtLeast(0)
        val missing = (pause - gap.coerceAtLeast(0) - 120).coerceAtLeast(0)
        val silence = if (missing > 0) signal?.pause(pauseStart, expectedStart) ?: 0.5 else 0.0
        val pauseWeight = if (previous.explicitEnd) 0.01 + 0.03 * silence else 0.04 * silence
        return 0.06 * minOf(1.0, drift / 900.0) + pauseWeight * minOf(1.0, missing / 600.0) + correction
    }
}

private class Step(val phrase: Phrase, val previous: Step?, val score: Double, val earliestEnd: Long)

/** Keep only prefixes not dominated by a better score at an equal or earlier finish. */
private fun TreeMap<Long, Step>.offer(step: Step) {
    val end = step.earliestEnd
    if ((floorEntry(end)?.value?.score ?: 0.0) >= step.score) return
    while (true) {
        val next = ceilingEntry(end) ?: break
        if (next.value.score > step.score) break
        remove(next.key)
    }
    put(end, step)
}

/**
 * Dynamic programming over whole phrases. Skipping a row leaves the last occupied
 * interval in force; rows of another voice have an entirely independent frontier.
 */
internal fun solveSongPath(
    targets: List<AlignmentTarget>,
    candidates: List<List<SongCandidate>>,
    duration: Long,
    timing: SongTimeMap,
    checkActive: () -> Unit = {},
    signal: GenerationSignal? = null,
): List<List<LyricWord>> {
    require(targets.size == candidates.size && duration > 0)
    val result = MutableList(targets.size) { emptyList<LyricWord>() }
    for (voice in targets.indices.groupBy { targets[it].voice }.values) {
        var adjacent = emptyList<Step>()
        val skipped = TreeMap<Long, Step>()
        for (i in voice) {
            checkActive()
            val line = targets[i]
            require(line.lowerBoundMs <= line.upperBoundMs) { "第 ${i + 1} 行的已有逐字时间边界冲突。" }
            val next = mutableListOf<Step>()
            for (candidate in candidates[i]) {
                if (candidate.reliability < 0.15 || !candidate.validFor(line, duration)) continue
                val phrase = Phrase(i, candidate, timing.map(line.startMs), timing.map(line.endMs), line, duration,
                    timing.useTimePriors)
                if (phrase.latest < phrase.earliest || phrase.reward <= 0.0) continue
                val frontier = TreeMap<Long, Step>()
                fun extend(previous: Step?, cost: Double = 0.0) {
                    val start = maxOf(phrase.earliest, previous?.earliestEnd ?: 0L)
                    if (start > phrase.latest) return
                    val score = (previous?.score ?: 0.0) + phrase.reward - cost
                    frontier.offer(Step(phrase, previous, score, start + phrase.length))
                }
                // Earlier skipped prefixes are interchangeable below the lower bound.
                // The remaining interval has at most 80 distinct integer end times.
                extend(skipped.floorEntry(phrase.earliest)?.value)
                for (prior in skipped.subMap(phrase.earliest, false, phrase.latest, true).values) extend(prior)
                for (prior in adjacent) extend(prior, phrase.transitionCost(prior.phrase, signal))
                next.addAll(frontier.values)
            }
            adjacent.forEach(skipped::offer)
            adjacent = next
        }
        adjacent.forEach(skipped::offer)
        val last = skipped.lastEntry()?.value ?: continue
        val path = generateSequence(last) { it.previous }.map { it.phrase }.toList().asReversed()
        projectPhrases(path, result)
    }
    return result
}

/** Subtract cumulative sung duration to turn non-overlap into ordinary isotonic order.
 * Pool adjacent violators with reliability weights and intersected hard bounds. */
private fun projectPhrases(path: List<Phrase>, result: MutableList<List<LyricWord>>) {
    var prefix = 0L
    val placements = path.map { phrase ->
        val stability = phrase.candidate.reliability
        val point = Placement(phrase.start - prefix, phrase.earliest - prefix, phrase.latest - prefix,
            1 + 8 * stability * stability)
        prefix += phrase.length
        point
    }
    val times = orderedTimes(placements)
    prefix = 0L
    for ((i, p) in path.withIndex()) {
        val shift = times[i] + prefix - p.start
        val words = p.candidate.match.words
        result[p.index] = if (shift == 0L) words else words.map {
            it.copy(startMs = it.startMs + shift, endMs = it.endMs + shift)
        }
        prefix += p.length
    }
}

internal data class Placement(val time: Long, val lower: Long, val upper: Long, val weight: Double)

internal fun orderedTimes(points: List<Placement>): LongArray {
    class Block(val first: Int, val lower: Long, val upper: Long, val sum: Double, val weight: Double) {
        val mean = (sum / weight).coerceIn(lower.toDouble(), upper.toDouble())
    }
    val blocks = mutableListOf<Block>()
    for ((i, p) in points.withIndex()) {
        var block = Block(i, p.lower, p.upper, p.time * p.weight, p.weight)
        while (blocks.isNotEmpty() && blocks.last().mean > block.mean) {
            val left = blocks.removeAt(blocks.lastIndex)
            block = Block(left.first, maxOf(left.lower, block.lower), minOf(left.upper, block.upper),
                left.sum + block.sum, left.weight + block.weight)
        }
        blocks += block
    }
    val result = LongArray(points.size)
    for ((i, block) in blocks.withIndex()) {
        result.fill(block.mean.roundToLong(), block.first, blocks.getOrNull(i + 1)?.first ?: points.size)
    }
    return result
}
