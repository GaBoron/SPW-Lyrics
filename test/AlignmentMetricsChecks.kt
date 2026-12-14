package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.MmsAligner
import dev.gaboron.spwlyrics.application.generation.alignJoint
import dev.gaboron.spwlyrics.domain.LyricWord
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sin
import kotlin.system.measureNanoTime

/** A reproducible boundary benchmark, not an estimate of accuracy on real recordings. */
internal object AlignmentMetricsChecks {
    private val vocab = (listOf("<blank>", "'") + ('a'..'z').map(Char::toString)).withIndex()
        .associate { it.value to it.index }

    // Times and pronunciations are annotated independently of the decoder. A trailing vowel
    // may still sound after the last high-probability MMS frame.
    private data class Note(val text: String, val phones: String, val start: Int, val end: Int, val release: Int = end)

    private val phrases = listOf(
        listOf(Note("你", "ni", 300, 520), Note("好", "hao", 660, 940)),
        listOf(Note("a ", "a", 340, 400), Note("b ", "b", 400, 440), Note("i ", "i", 440, 500), Note("d", "d", 500, 560)),
        listOf(Note("la", "la", 280, 420, 1_080)),
        listOf(Note("音", "yin", 380, 620), Note("乐", "yue", 620, 960)),
        listOf(Note("你 ", "ni", 360, 520), Note("go", "go", 560, 780)),
        listOf(Note("你", "ni", 420, 620), Note("好", "hao", 760, 1_060)),
        listOf(Note("no ", "no", 700, 820), Note("way", "way", 860, 1_020)),
        emptyList(), // Unperformed subtitle. Never reward an invented alignment.
    )
    private const val WINDOW = 1_400L
    private val targets = phrases.mapIndexed { i, notes ->
        val from = i * WINDOW
        AlignmentTarget(notes.joinToString("") { it.text }.ifEmpty { "absent" },
            from + 300, from + 1_040, from, from + WINDOW)
    }
    private val truth = phrases.mapIndexed { i, notes ->
        notes.map { LyricWord(i * WINDOW + it.start, i * WINDOW + it.release, it.text) }
    }

    fun run() {
        val pcm = FloatArray((WINDOW * phrases.size * 16).toInt())
        val tensors = phrases.mapIndexed { i, notes ->
            val labels = IntArray((WINDOW / 20).toInt())
            for (note in notes) {
                for (frame in note.start / 20 until note.end / 20) {
                    val index = (frame * 20 - note.start) * note.phones.length / (note.end - note.start)
                    labels[frame] = vocab.getValue(note.phones[index].toString())
                }
                for (sample in note.start * 16 until note.release * 16) {
                    pcm[i * labels.size * 320 + sample] = (.3 * sin(sample * 2 * PI * 220 / 16_000)).toFloat()
                }
            }
            Array(labels.size) { t ->
                FloatArray(vocab.size) { id -> ln(if (id == labels[t]) .99 else .01 / (vocab.size - 1)).toFloat() }
            }
        }

        // Anchor boxes force identical input windows in all arms. Reading the tensor counts
        // as one simulated inference. A duplicate retry on the same box would fail the check.
        fun experiment(name: String, joint: Boolean, duration: Boolean): Long {
            var calls = 0
            fun model(i: Int) = MmsAligner(vocab = vocab) {
                check(it.size == tensors[i].size * 320)
                calls++
                tensors[i]
            }
            val decoded: List<List<LyricWord>>
            val nanos = measureNanoTime {
                decoded = if (joint) {
                    alignJoint(pcm, targets, isolated = true, checkActive = {}, progress = {}) {
                        samples, start, text, onset, signal, tempo ->
                        check(start % WINDOW == 0L)
                        model((start / WINDOW).toInt()).candidates(samples, start, text, expectedOnsetMs = onset,
                            signal = signal, tempoScale = tempo)
                    }
                } else targets.mapIndexed { i, row ->
                    val samples = pcm.copyOfRange((i * WINDOW * 16).toInt(), ((i + 1) * WINDOW * 16).toInt())
                    val decoder = model(i)
                    if (duration) decoder.candidates(samples, row.lowerBoundMs, row.text,
                        expectedOnsetMs = row.startMs).firstOrNull()?.words.orEmpty()
                    else decoder.align(samples, row.lowerBoundMs, row.text, expectedOnsetMs = row.startMs).words
                }
            }
            check(calls == phrases.size)
            val metrics = measure(decoded)
            println("Synthetic $name: $metrics; solveUs=${nanos / 1_000}, tensorReads=$calls, retries=${calls - phrases.size}")
            if (joint) {
                check(decoded.last().isEmpty())
                check(metrics.unmatched == 0 && metrics.violations == 0 && metrics.wrongLines == 0)
                check(metrics.p(95) <= 50 && metrics.severe == 0)
            }
            return nanos
        }
        val baseline = experiment("CTC", joint = false, duration = false)
        experiment("duration + pronunciation only", joint = false, duration = true)
        val joint = experiment("joint", joint = true, duration = true)
        println("Synthetic joint - CTC: ${(joint - baseline) / 1_000} us (single run including JVM warmup; no ONNX)")
    }

    // MAE and nearest-rank quantiles describe matched references. Hit rates use *all*
    // reference boundaries, so discarding difficult lines cannot increase the numerator.
    private class Metrics {
        val starts = mutableListOf<Long>()
        val ends = mutableListOf<Long>()
        val pauses = mutableListOf<Long>()
        var violations = 0
        var unmatched = 0
        var wrongLines = 0
        var falsePositives = 0
        val errors get() = (starts + ends).sorted()
        val severe get() = errors.count { it > 500 }
        fun p(percent: Int) = errors.getOrNull((errors.size * percent - 1) / 100) ?: Long.MAX_VALUE

        override fun toString(): String {
            val total = truth.sumOf { it.size }
            val hits = listOf(50, 100, 200).joinToString("/") { threshold -> errors.count { it <= threshold }.toString() }
            fun mean(values: List<Long>) = if (values.isEmpty()) "n/a" else "%.1f".format(Locale.ROOT, values.average())
            return "start/end MAE=${mean(starts)}/${mean(ends)} ms, P50/90/95=${p(50)}/${p(90)}/${p(95)} ms, " +
                "hits50/100/200=$hits (of ${total * 2}), >500ms=$severe/${total * 2}, " +
                "wrongLines=$wrongLines/${truth.count { it.isNotEmpty() }}, pauseMAE=${mean(pauses)} ms, " +
                "unmatched=$unmatched/$total, falsePositiveLines=$falsePositives/${truth.count { it.isEmpty() }}, " +
                "hardViolations=$violations"
        }
    }

    private fun measure(actual: List<List<LyricWord>>): Metrics = Metrics().apply {
        check(actual.size == truth.size)
        var previousEnd = 0L
        for ((i, expected) in truth.withIndex()) {
            val words = actual[i]
            val row = targets[i]
            if (words.isNotEmpty() && words.joinToString("") { it.text } != row.text) violations++
            for (word in words) {
                if (word.startMs < maxOf(previousEnd, row.lowerBoundMs) ||
                    word.endMs !in (word.startMs + 1)..row.upperBoundMs) violations++
                previousEnd = word.endMs
            }
            if (expected.isEmpty()) {
                if (words.isNotEmpty()) falsePositives++
                continue
            }
            if (words.map { it.text } != expected.map { it.text }) {
                unmatched += expected.size
                continue
            }
            if (words.last().endMs <= expected.first().startMs || words.first().startMs >= expected.last().endMs) wrongLines++
            for (j in expected.indices) {
                starts += abs(words[j].startMs - expected[j].startMs)
                ends += abs(words[j].endMs - expected[j].endMs)
                if (j > 0) {
                    val pause = expected[j].startMs - expected[j - 1].endMs
                    if (pause > 0) pauses += abs(words[j].startMs - words[j - 1].endMs - pause)
                }
            }
        }
    }
}
