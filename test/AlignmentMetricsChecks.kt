package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.AlignmentWindowDecoder
import dev.gaboron.spwlyrics.application.generation.JointAblations
import dev.gaboron.spwlyrics.application.generation.MmsAligner
import dev.gaboron.spwlyrics.application.generation.VocalEnvelope
import dev.gaboron.spwlyrics.application.generation.alignJoint
import dev.gaboron.spwlyrics.application.generation.processAlignment
import dev.gaboron.spwlyrics.domain.LyricWord
import java.nio.file.Path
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

        evaluate("Synthetic", pcm, targets, truth, vocab, isolated = true) { start, samples ->
            check(start % WINDOW == 0L && samples.size.toLong() == WINDOW * 16L)
            tensors[(start / WINDOW).toInt()]
        }
        System.getenv("SPW_ALIGNMENT_BENCHMARK")?.let { JamendoAlignmentChecks.run(Path.of(it)) }
    }

    private data class Window(val start: Long, val samples: Int)
    private data class Tensor(val frames: Array<FloatArray>, val inferenceNs: Long)
    private data class Arm(
        val label: String,
        val flags: JointAblations = JointAblations(),
        val variants: Boolean = true,
        val duration: Boolean = true,
    )

    private val arms = listOf(
        Arm("joint"),
        Arm("-variants", variants = false),
        Arm("-duration", duration = false),
        Arm("-signal", JointAblations(signals = false)),
        Arm("-adaptation", JointAblations(adaptation = false)),
        Arm("-repeats", JointAblations(structure = false)),
        Arm("-rhythm", JointAblations(rhythm = false)),
        Arm("-songPath", JointAblations(songPath = false)),
        Arm("-timeMap", JointAblations(timeMap = false)),
        Arm("-uncertainty", JointAblations(uncertainty = false)),
        Arm("-retries", JointAblations(retries = false)),
        Arm("-structure", JointAblations(structure = false, rhythm = false)),
        Arm("-feedback", JointAblations(adaptation = false, uncertainty = false, retries = false)),
    )

    /** Hold source, annotations and tensors fixed. New windows are billed even on cache hits. */
    fun evaluate(
        name: String,
        pcm: FloatArray,
        targets: List<AlignmentTarget>,
        truth: List<List<LyricWord>>,
        vocabulary: Map<String, Int>,
        isolated: Boolean,
        predict: (Long, FloatArray) -> Array<FloatArray>,
    ) {
        val cache = mutableMapOf<Window, Tensor>()
        val firstPass = mutableListOf<Pair<Window, Long?>>()
        var joint = emptyList<List<LyricWord>>()
        val total = truth.sumOf { it.size }
        val rows = truth.count { it.isNotEmpty() }
        println("Benchmark $name: $rows sung, ${targets.size - rows} unperformed, $total annotated units")

        for (arm in arms) {
            var reads = 0
            var decodes = 0
            var elapsedInference = 0L
            var billedInference = 0L
            var retryInference = 0L
            val decoded: List<List<LyricWord>>
            val elapsed = measureNanoTime {
                decoded = alignJoint(pcm, targets, isolated, {}, {}, ablations = arm.flags.copy(completeDraft = false),
                    prepareWindow = { samples, start, text ->
                        val window = Window(start, samples.size)
                        val index = reads++
                        val decoder = MmsAligner(vocab = vocabulary) {
                            val tensor = cache.getOrPut(window) {
                                val frames: Array<FloatArray>
                                val nanos = measureNanoTime { frames = predict(start, it) }
                                elapsedInference += nanos
                                Tensor(frames, nanos)
                            }
                            billedInference += tensor.inferenceNs
                            if (index >= targets.size) retryInference += tensor.inferenceNs
                            tensor.frames
                        }.prepareWindow(samples, start, text, useVariants = arm.variants, useDuration = arm.duration)
                        val prepared: AlignmentWindowDecoder = { expected, signal, tempo, range ->
                            if (arm == arms.first() && firstPass.size == index && index < targets.size) {
                                check(targets[index].text == text)
                                firstPass += window to expected
                            }
                            decodes++
                            decoder(expected, signal, tempo, range)
                        }
                        prepared
                    }) { _, _, _, _, _, _ -> error("The benchmark requires the production window decoder") }
            }
            val metrics = measure(decoded, targets, truth, pcm.size / 16L)
            val retries = reads - targets.size
            println("$name ${arm.label}: $metrics; solveUs=${(elapsed - elapsedInference) / 1_000}, " +
                "windows=$reads, extra=$retries, decodes=$decodes, modelUs=${billedInference / 1_000}, extraModelUs=${retryInference / 1_000}")
            check(metrics.violations == 0)
            check(retries in 0..minOf(32, maxOf(3, (targets.size + 3) / 4)))
            check(decodes in reads..(reads + 2 * maxOf(3, (targets.size + 3) / 4)))
            if (arm == arms.first()) joint = decoded
            if (arm == arms.first() && name == "Synthetic") {
                check(decoded.last().isEmpty())
                check(metrics.unmatched == 0 && metrics.wrongLines == 0)
                check(checkNotNull(metrics.p(95)) <= 50 && metrics.severe == 0)
            }
        }

        // Reuse the exact first-pass tensors, windows and prior used by the full run.
        // No postprocessing: overlaps here are diagnostics for raw CTC, not output to save.
        check(firstPass.size == targets.size)
        val hits: List<AcousticMatch>
        val nanos = measureNanoTime {
            hits = firstPass.mapIndexed { i, (window, onset) ->
                val samples = pcm.copyOfRange((window.start * 16).toInt(), (window.start * 16).toInt() + window.samples)
                MmsAligner(vocab = vocabulary) { cache.getValue(window).frames }
                    .align(samples, window.start, targets[i].text, expectedOnsetMs = onset)
            }
        }
        val baseline = hits.map { it.words }
        println("$name raw CTC: ${measure(baseline, targets, truth, pcm.size / 16L)}; solveUs=${nanos / 1_000}, " +
            "windows=${firstPass.size}, modelUs=${firstPass.sumOf { cache.getValue(it.first).inferenceNs } / 1_000}")

        // Include the pre-joint postprocessor on the same windows, not just uncorrected CTC.
        val cleaned: List<List<LyricWord>>
        val postNs = measureNanoTime {
            val rms = VocalEnvelope.fromPcm(pcm, 20) {}
            val onsets = if (isolated) VocalEnvelope.fromPcm(pcm, 10) {} else null
            cleaned = processAlignment(targets, hits, pcm.size / 16L, rms, onsets)
        }
        println("$name processed CTC: ${measure(cleaned, targets, truth, pcm.size / 16L)}; solveUs=${(nanos + postNs) / 1_000}")

        // Compare exactly the same words, as well as reporting the cost of abstention above.
        val common = truth.indices.filter { i ->
            val expected = truth[i].map { it.text }
            expected.isNotEmpty() && expected == baseline[i].map { it.text } && expected == cleaned[i].map { it.text } && expected == joint[i].map { it.text }
        }
        val shared = common.map(truth::get)
        fun paired(result: List<List<LyricWord>>) =
            measure(common.map(result::get), common.map(targets::get), shared, pcm.size / 16L)
        val pairedUnits = shared.sumOf { it.size }
        println("$name paired ($pairedUnits/$total units) CTC: ${paired(baseline)}; " +
            "processed: ${paired(cleaned)}; joint: ${paired(joint)}")
        // Legality alone cannot catch a sparse-label gate that silently drops most lyrics.
        check(total > 0 && pairedUnits * 10 >= total * 9) {
            "$name: less than 90% of annotated units aligned by all compared methods"
        }
    }

    // MAE and nearest-rank quantiles describe matched references. Hit rates use *all*
    // reference boundaries, so discarding difficult lines cannot increase the numerator.
    private class Metrics(val truth: List<List<LyricWord>>) {
        val starts = mutableListOf<Long>()
        val ends = mutableListOf<Long>()
        val pauses = mutableListOf<Long>()
        var violations = 0
        var unmatched = 0
        var wrongLines = 0
        var falsePositives = 0
        val errors get() = (starts + ends).sorted()
        val severe get() = errors.count { it > 500 }
        fun p(percent: Int) = errors.getOrNull((errors.size * percent - 1) / 100)

        override fun toString(): String {
            val total = truth.sumOf { it.size }
            val hits = listOf(50, 100, 200).joinToString("/") { threshold -> errors.count { it <= threshold }.toString() }
            fun mean(values: List<Long>) = if (values.isEmpty()) "n/a" else "%.1f".format(Locale.ROOT, values.average())
            val percentiles = listOf(50, 90, 95).joinToString("/") { p(it)?.toString() ?: "n/a" }
            val absent = truth.count { it.isEmpty() }
            val falseAlarm = if (absent == 0) "n/a" else "$falsePositives/$absent"
            return "start/end MAE=${mean(starts)}/${mean(ends)} ms, P50/90/95=$percentiles ms, " +
                "hits50/100/200=$hits (of ${total * 2}), >500ms=$severe/${total * 2}, " +
                "wrongLines=$wrongLines/${truth.count { it.isNotEmpty() }}, pauseMAE=${mean(pauses)} ms, " +
                "unmatched=$unmatched/$total, falsePositiveLines=$falseAlarm, " +
                "hardViolations=$violations"
        }
    }

    private fun measure(
        actual: List<List<LyricWord>>,
        targets: List<AlignmentTarget>,
        truth: List<List<LyricWord>>,
        duration: Long,
    ): Metrics = Metrics(truth).apply {
        check(actual.size == truth.size)
        val endsByVoice = mutableMapOf<String, Long>()
        for ((i, expected) in truth.withIndex()) {
            val words = actual[i]
            val row = targets[i]
            if (words.isNotEmpty() && words.joinToString("") { it.text } != row.text) violations++
            for (word in words) {
                if (word.startMs < maxOf(endsByVoice[row.voice] ?: 0L, row.lowerBoundMs) ||
                    word.endMs !in (word.startMs + 1)..minOf(row.upperBoundMs, duration)) violations++
                endsByVoice[row.voice] = word.endMs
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
