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
    vocab: Map<String, Int>,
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
    ): List<AcousticMatch> {
        checkActive()
        if (samples.size < 400 || unsupported(text)) return emptyList()
        val units = AlignmentPronunciation.units(text, language)
        if (units.isEmpty() || units.any { it.reading.isEmpty() }) return emptyList()
        return decodePronunciations(
            infer(samples), blank, letters, units, startMs, samples.size / 16.0,
            expectedOnsetMs, checkActive, signal, tempoScale,
        )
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
        val units = AlignmentPronunciation.units(text, language)
        val candidates = if (samples.size < 400 || unsupported(text) || units.isEmpty() || units.any { it.reading.isEmpty() }) emptyList()
        else decodePronunciations(
            shared, blank, letters, units, startMs, samples.size / 16.0, expectedOnsetMs, checkActive, signal, tempoScale,
        )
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
