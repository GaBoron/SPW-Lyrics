package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round

internal data class AcousticMatch(
    val words: List<LyricWord>,
    val pauseAfter: List<Boolean>,
    val confidence: Double,
    val readings: List<String> = emptyList(),
    val cost: Double = 0.0,
)

/** MMS-FA emits one row of log probabilities per frame for a 16 kHz mono window. */
internal class MmsAligner(
    private val checkActive: () -> Unit = {},
    private val vocab: Map<String, Int>,
    private val infer: (FloatArray) -> Array<FloatArray>,
) {
    private val blank = vocab.getValue("<blank>")
    private val letters = vocab.filterKeys { it.length == 1 }.mapKeys { it.key.single() }

    // Punctuation is carried by a neighbouring word; an unsupported alphabet must not be
    // silently treated as punctuation when mixed with a supported script.
    private fun unsupported(text: String) = text.codePoints().anyMatch { cp ->
        Character.isLetter(cp) && when (Character.UnicodeScript.of(cp)) {
            Character.UnicodeScript.LATIN, Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL, Character.UnicodeScript.COMMON -> false
            else -> true
        }
    }

    fun candidates(
        samples: FloatArray,
        startMs: Long,
        text: String,
        language: String? = null,
        expectedOnsetMs: Long? = null,
        signal: GenerationSignal? = null,
        tempoScale: Double = 1.0,
        useVariants: Boolean = true,
        useDuration: Boolean = true,
        expectedRange: LongRange? = null,
    ): List<AcousticMatch> =
        prepareWindow(samples, startMs, text, language, useVariants, useDuration)(expectedOnsetMs, signal, tempoScale, expectedRange)

    /** Retain the tensor, not the source PCM. Local retries change priors without re-running MMS. */
    fun prepareWindow(
        samples: FloatArray,
        startMs: Long,
        text: String,
        language: String? = null,
        useVariants: Boolean = true,
        useDuration: Boolean = true,
    ): (expectedOnsetMs: Long?, signal: GenerationSignal?, tempoScale: Double, expectedRange: LongRange?) -> List<AcousticMatch> {
        checkActive()
        val units = if (samples.size < 400 || unsupported(text)) emptyList()
        else AlignmentPronunciation.units(text, language)
        if (units.isEmpty() || units.any { it.reading.isEmpty() }) return { _, _, _, _ -> checkActive(); emptyList() }
        val durationMs = samples.size / 16.0
        val frames = infer(samples)
        return { expected, signal, tempo, range ->
            val matches = decodePronunciations(
                frames, blank, letters, units, startMs, durationMs, expected, checkActive, signal, tempo,
                useVariants, useDuration,
            )
            val seeds = seeds(frames, units, startMs, durationMs, expected, range)
            val ranked = (matches + seeds).sortedBy { it.cost }.distinctBy { it.words to it.readings }
            // Test the actual best reading. The default dictionary spelling may be wrong
            // (polyphones, linked words), so it cannot veto a winning pronunciation.
            val support = if (ranked.isEmpty() || ranked.maxOf { it.confidence } >= 85.0) 1.0
                else orderSupport(frames, ranked.first().readings)
            if (support == 1.0) ranked else ranked.map {
                it.copy(confidence = it.confidence * support, cost = 1 - (1 - it.cost) * support)
            }
        }
    }

    /**
     * A forced alignment may find a few common letters in completely unrelated singing.
     * Contrast ordered label peaks with the same labels in five different orders, so neither
     * line length nor a plentiful vowel can win by itself. This diagnostic emits no boundaries.
     * The max-plus scan uses a single score row and cannot consume a frame twice.
     */
    private fun orderSupport(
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

    /** Seed the joint solver with legal CTC paths on the whole window and, when available,
     * a smaller lyric interval. These compete with, never clamp or replace, the segmental
     * hypotheses. The legacy equal-spacing fallback is deliberately unreachable here. */
    private fun seeds(
        frames: Array<FloatArray>,
        units: List<AlignmentUnit>,
        startMs: Long,
        durationMs: Double,
        expectedOnsetMs: Long?,
        range: LongRange?,
    ): List<AcousticMatch> {
        val n = units.sumOf { it.reading.length.toLong() }
        if (frames.isEmpty() || frames.size > 1_600 || n > frames.size || n * frames.size > 1_200_000L) return emptyList()
        val ids = IntArray(n.toInt())
        var at = 0
        for (unit in units) for (symbol in unit.reading) {
            val id = letters[symbol] ?: return emptyList()
            if (id == blank || id !in frames.first().indices) return emptyList()
            ids[at++] = id
        }
        val ms = frameTimes(startMs, durationMs, frames.size)
        val evidence = LabelEvidence(frames, blank, letters.values.filter { it in frames.first().indices && it != blank })
        fun seed(lo: Int, hi: Int): AcousticMatch? {
            if (hi - lo < ids.size) return null
            val slice = if (lo == 0 && hi == frames.size) frames else frames.copyOfRange(lo, hi)
            val prior = expectedOnsetMs?.let { expected ->
                DoubleArray(slice.size) { ((abs(ms[lo + it].toDouble() - expected) - 120) / 400).coerceIn(0.0, 3.0) }
            }
            val path = decode(slice, ids, prior) ?: return null
            var sum = 0.0
            var next = 0
            val words = units.map { unit ->
                val start = ms[lo + path.starts[next]]
                var anchor = false
                var unitPeak = 0.0
                repeat(unit.reading.length) {
                    var peak = Double.NEGATIVE_INFINITY
                    for (t in path.starts[next] until path.ends[next]) {
                        val raw = slice[t][ids[next]].toDouble()
                        if (evidence.supports(lo + t, raw)) anchor = true
                        peak = maxOf(peak, evidence.peak(lo + t, raw))
                    }
                    unitPeak += peak
                    next++
                }
                val end = ms[lo + path.ends[next - 1]]
                if (!anchor || unitPeak < -7.5 * unit.reading.length || end <= start) return null
                sum += unitPeak
                LyricWord(start, end, unit.text)
            }
            val confidence = evidence.confidence(sum / ids.size)
            return AcousticMatch(words, units.map { it.pauseAfter }, round(1_000 * confidence) / 10,
                units.map { it.reading }, 1 - confidence)
        }
        val full = seed(0, frames.size)
        val inner = range?.let {
            val lo = ms.indexOfFirst { t -> t >= it.first }
            val hi = ms.indexOfLast { t -> t <= it.last }
            if (lo >= 0 && hi > lo && (lo != 0 || hi != frames.size)) seed(lo, hi) else null
        }
        return listOfNotNull(full, inner)
    }

    /** Regression comparison only. Both searches see the same immutable MMS output. */
    fun compareWindow(
        samples: FloatArray,
        startMs: Long,
        text: String,
        language: String? = null,
        expectedOnsetMs: Long? = null,
        signal: GenerationSignal? = null,
        tempoScale: Double = 1.0,
    ): Pair<AcousticMatch, List<AcousticMatch>> {
        val shared by lazy { infer(samples) }
        val baseline = baseline(samples, startMs, text, language, expectedOnsetMs) { shared }
        val candidates = MmsAligner(checkActive, vocab) {
            shared
        }.candidates(samples, startMs, text, language, expectedOnsetMs, signal, tempoScale)
        return baseline to candidates
    }

    /** Original CTC baseline, including its fallback, for comparison only. Never used to time a document. */
    fun align(
        samples: FloatArray,
        startMs: Long,
        text: String,
        language: String? = null,
        expectedOnsetMs: Long? = null,
    ) = baseline(samples, startMs, text, language, expectedOnsetMs, infer)

    private fun baseline(
        samples: FloatArray,
        startMs: Long,
        text: String,
        language: String?,
        expectedOnsetMs: Long?,
        predict: (FloatArray) -> Array<FloatArray>,
    ): AcousticMatch {
        checkActive()
        val units = AlignmentPronunciation.units(text, language)
        val pauses = units.map { it.pauseAfter }
        val durationMs = samples.size / 16.0
        // Very short or unpronounceable windows can still be edited. A low score requests a wider retry.
        fun approximate(): AcousticMatch {
            fun at(index: Int) = startMs + round(durationMs * index / units.size).toLong()
            return AcousticMatch(units.mapIndexed { i, unit -> LyricWord(at(i), at(i + 1), unit.text) }, pauses, 40.0)
        }
        if (samples.size < 400 || units.none { it.reading.isNotEmpty() }) return approximate()
        val frames = predict(samples)
        val symbols = units.sumOf { it.reading.length }
        if (symbols > frames.size) return approximate()
        val ids = IntArray(symbols)
        var next = 0
        for (unit in units) for (letter in unit.reading) {
            ids[next++] = requireNotNull(letters[letter]) { "对齐模型词表缺少字符：$letter" }
        }
        // Charge the onset prior once, on entering the first nonblank state. Capping
        // the cost lets a clear acoustic match beat an inaccurate line timestamp.
        val onsetCost = expectedOnsetMs?.let { expected ->
            DoubleArray(frames.size) { frame ->
                val distance = abs(startMs + frame * durationMs / frames.size - expected)
                ((distance - 120) / 400).coerceIn(0.0, 3.0)
            }
        }
        val path = decode(frames, ids, onsetCost) ?: return approximate()
        fun time(frame: Int) = startMs + round(frame * (durationMs / frames.size)).toLong()
        next = 0
        val words = units.map { unit ->
            val start = time(path.starts[next])
            next += unit.reading.length
            LyricWord(start, time(path.ends[next - 1]), unit.text)
        }
        val confidence = round(1000 * exp(0.28 * path.meanLogProbability.coerceIn(-8.0, 0.0))) / 10
        return AcousticMatch(words, pauses, confidence.coerceIn(15.0, 99.5))
    }

    private class Path(val starts: IntArray, val ends: IntArray, val meanLogProbability: Double)

    /** Even states are blanks. A repeated letter must cross a blank; other letters may skip it. */
    private fun decode(frames: Array<FloatArray>, ids: IntArray, onsetCost: DoubleArray?): Path? {
        val repeated = (1 until ids.size).count { ids[it - 1] == ids[it] }
        if (ids.size + repeated > frames.size) return null
        val width = frames.first().size
        require(blank in 0 until width && ids.all { it != blank && it in 0 until width } &&
            frames.all { row -> row.size == width && row.all { it.isFinite() } }) { "对齐模型输出与词表不匹配。" }

        val states = IntArray(2 * ids.size + 1) { s -> if (s % 2 == 0) blank else ids[s / 2] }
        // Two score rows suffice. Remember only the 0, 1 or 2 state advance for backtracking.
        var previous = DoubleArray(states.size) { Double.NEGATIVE_INFINITY }
        var current = DoubleArray(states.size) { Double.NEGATIVE_INFINITY }
        val moves = Array(frames.size) { ByteArray(states.size) }
        previous[0] = frames[0][blank].toDouble()
        previous[1] = frames[0][ids.first()].toDouble() - (onsetCost?.get(0) ?: 0.0)
        for (t in 1 until frames.size) {
            if (t % 32 == 0) checkActive()
            for (s in 0..minOf(states.lastIndex, 2 * t + 1)) {
                var source = s
                var best = previous[s]
                if (s > 0) {
                    val advance = previous[s - 1] - if (s == 1) onsetCost?.get(t) ?: 0.0 else 0.0
                    if (advance > best) {
                        source = s - 1
                        best = advance
                    }
                }
                if (s > 1 && states[s] != states[s - 2] && previous[s - 2] > best) {
                    source = s - 2
                    best = previous[source]
                }
                current[s] = best + frames[t][states[s]]
                moves[t][s] = (s - source).toByte()
            }
            val swap = current
            current = previous
            previous = swap
        }

        var state = states.lastIndex
        if (previous[state - 1] > previous[state]) state--
        val starts = IntArray(ids.size)
        val ends = IntArray(ids.size)
        var sum = 0.0
        var count = 0
        for (t in frames.indices.reversed()) {
            if (state % 2 == 1) {
                val index = state / 2
                starts[index] = t
                if (ends[index] == 0) ends[index] = t + 1
                sum += frames[t][states[state]]
                count++
            }
            state -= moves[t][state]
        }
        return Path(starts, ends, sum / count)
    }
}
