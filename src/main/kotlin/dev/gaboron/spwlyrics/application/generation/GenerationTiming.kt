package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.round
import kotlin.math.sqrt

/** Track-wide energy at 20 ms for sustain and 10 ms for isolated vocal onsets. */
internal class VocalEnvelope(private val frames: FloatArray, private val frameMs: Int) {
    private val peak: Double
    private val noise: Double
    private val sustain: Double
    private val voiced: Double
    private val activity: Double

    init {
        require(frames.all { it.isFinite() && it >= 0 }) { "音量包络数据无效。" }
        // These percentiles describe the entire track. Sort once, not per lyric line.
        val sorted = frames.sortedArray()
        fun percentile(fraction: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val position = sorted.lastIndex * fraction
            val lo = position.toInt()
            val hi = minOf(lo + 1, sorted.lastIndex)
            return sorted[lo] + (sorted[hi] - sorted[lo]) * (position - lo)
        }
        peak = sorted.lastOrNull()?.toDouble() ?: 0.0
        noise = percentile(0.10)
        sustain = minOf(peak * 0.12, maxOf(noise * 2.5, peak * 0.035))
        activity = maxOf(percentile(0.35) * 1.6, peak * 0.08)
        voiced = maxOf(percentile(0.25) * 1.4, peak * 0.04)
    }

    private fun frame(ms: Long) = round(ms.toDouble() / frameMs).toInt().coerceIn(0, frames.size)

    /** Count overlap using a prefix sum over disjoint lyric ranges, not one full-track mask per shift. */
    fun estimateOffset(lines: List<AlignmentTarget>): Long {
        if (peak <= 1e-6 || frames.size < 5) return 0
        val ranges = mutableListOf<IntRange>()
        for (line in lines) {
            val start = frame(line.startMs)
            val end = frame(line.endMs)
            if (start >= end) continue
            val previous = ranges.lastOrNull()
            if (previous != null && start <= previous.last + 1) {
                ranges[ranges.lastIndex] = previous.first until maxOf(previous.last + 1, end)
            } else ranges += start until end
        }
        if (ranges.sumOf { it.last - it.first + 1 } < 5) return 0
        val counts = IntArray(frames.size + 1)
        for (i in frames.indices) counts[i + 1] = counts[i] + if (frames[i] >= activity) 1 else 0
        val reach = minOf(5000 / frameMs, frames.lastIndex)
        val stride = round(50.0 / frameMs).toInt().coerceAtLeast(1)
        val steps = reach / stride
        val scores = IntArray(2 * steps + 1) { index ->
            val shift = (index - steps) * stride
            ranges.sumOf {
                counts[(it.last + 1 + shift).coerceIn(0, frames.size)] - counts[(it.first + shift).coerceIn(0, frames.size)]
            }
        }
        val best = scores.indices.maxBy { scores[it] }
        val median = scores.sortedArray()[steps]
        if (scores[best] <= maxOf(scores[steps] * 1.12, median * 1.25)) return 0
        return (best - steps).toLong() * stride * frameMs
    }

    /** Only trim genuinely quiet lead-in/out after vocal separation. The right endpoint is exclusive. */
    fun trim(start: Long, end: Long): LongRange {
        val full = start..end
        if (end - start <= 300 || peak <= 1e-6 || noise >= peak * 0.12) return full
        val range = frame(start) until frame(end)
        if (range.count() < 15) return full
        val local = range.maxOf { frames[it].toDouble() }
        if (local <= 1e-6) return full
        val threshold = minOf(local * 0.18, maxOf(noise * 3.0, local * 0.03))
        val first = range.first { frames[it] >= threshold }.toLong() * frameMs
        val last = (range.last { frames[it] >= threshold } + 1L) * frameMs
        val from = if (first - start > 500) first - 300 else start
        val to = if (end - last > 650) last + 400 else end
        return if (to - from < 300) full else from..to
    }

    private fun silence(from: Long, to: Long): Int {
        var longest = 0
        var length = 0
        for (i in frame(from) until frame(to)) {
            length = if (frames[i] < sustain) length + 1 else 0
            longest = maxOf(longest, length)
        }
        return longest * frameMs
    }

    fun extend(end: Long, limit: Long, last: Boolean, pause: Boolean): Long {
        if (end >= limit || peak <= 1e-6) return end
        val gap = limit - end
        if (!last) {
            val silence = silence(end, limit)
            val breath = (pause && gap >= 220 && silence >= 140) || (gap >= 380 && silence >= 220)
            if (!breath) return limit
        }
        var next = end
        var quietFrames = 0
        val cap = minOf(end + 1_800, limit)
        for (i in frame(end) until frame(cap)) {
            if (frames[i] >= sustain) {
                next = minOf((i + 1L) * frameMs, cap)
                quietFrames = 0
            } else if (++quietFrames == 4) break
        }
        return if (!last && limit - next < 90) limit else next
    }

    /** Avoid trimming quiet starts on noisy tracks or treating a single transient as an onset. */
    fun onset(word: LyricWord): Long {
        val start = word.startMs
        if (peak <= 1e-6 || noise >= peak * 0.12 || word.endMs - start < 90 + frameMs) return start
        val first = frame(start)
        val stop = frame(word.endMs + 300)
        val localPeak = (first until stop).maxOfOrNull { frames[it].toDouble() } ?: return start
        if (localPeak < maxOf(noise * 4, peak * 0.04)) return start
        val threshold = maxOf(noise * 5, minOf(localPeak * 0.18, peak * 0.08))
        if (frames[first] >= threshold) return start
        val last = minOf(frames.lastIndex, frame(minOf(start + 260, word.endMs - 90)))
        for (i in first + 1..last) {
            if (frames[i] >= threshold && (i == frames.lastIndex || frames[i + 1] >= threshold * 0.65)) {
                return (i.toLong() * frameMs - 10).coerceIn(start, word.endMs - 90)
            }
        }
        return start
    }

    fun confidence(words: List<LyricWord>, acousticScore: Double): Double {
        if (words.isEmpty()) return 0.0
        val hits = words.count { word ->
            val start = frame(word.startMs)
            word.endMs > word.startMs && peak > 1e-6 &&
                (start until maxOf(start + 1, frame(word.endMs))).any { it in frames.indices && frames[it] >= voiced }
        }
        val combined = 0.72 * acousticScore + 28.0 * hits / words.size
        return (round(combined * 10) / 10).coerceIn(10.0, 99.5)
    }

    companion object {
        fun fromPcm(pcm: FloatArray, frameMs: Int, checkActive: () -> Unit): VocalEnvelope {
            val hop = frameMs * 16
            val levels = FloatArray((pcm.size + hop - 1) / hop) { frame ->
                if (frame % 256 == 0) checkActive()
                val first = frame * hop
                var energy = 0.0
                for (i in first until minOf(first + hop, pcm.size)) energy += pcm[i] * pcm[i]
                sqrt(energy / hop + 1e-12).toFloat()
            }
            return VocalEnvelope(levels, frameMs)
        }
    }
}

/** Borrow only from adjacent syllables in the same breath; never shift the phrase boundaries. */
internal fun smoothSyllables(words: MutableList<LyricWord>, pauses: List<Boolean>) {
    if (words.size < 2) return
    val span = words.last().endMs - words.first().startMs
    val minimum = round(span.toDouble() / words.size * 0.35).toLong().coerceIn(65, 105)
    var first = 0
    for (last in words.indices) {
        if (last != words.lastIndex && pauses.getOrNull(last) != true &&
            words[last + 1].startMs - words[last].endMs <= 15) continue
        val target = minOf(minimum, (words[last].endMs - words[first].startMs) / (last - first + 1))
        fun spare(word: LyricWord) = (word.endMs - word.startMs - target).coerceAtLeast(0)
        repeat(2) {
            for (i in first..last) {
                val word = words[i]
                val need = target - (word.endMs - word.startMs)
                if (need <= 0) continue
                val left = if (i > first && words[i - 1].endMs == word.startMs) spare(words[i - 1]) else 0
                val right = if (i < last && words[i + 1].startMs == word.endMs) spare(words[i + 1]) else 0
                if (left + right == 0L) continue
                val take = minOf(need, left + right)
                val before = round(take * (left.toDouble() / (left + right))).toLong()
                val after = take - before
                if (before > 0) words[i - 1] = words[i - 1].copy(endMs = word.startMs - before)
                if (after > 0) words[i + 1] = words[i + 1].copy(startMs = word.endMs + after)
                words[i] = word.copy(startMs = word.startMs - before, endMs = word.endMs + after)
            }
        }
        first = last + 1
    }
}
