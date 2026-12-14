package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AlignmentUnit
import dev.gaboron.spwlyrics.application.generation.MmsAligner
import dev.gaboron.spwlyrics.application.generation.decodePronunciations
import dev.gaboron.spwlyrics.application.generation.pronunciationEdges
import dev.gaboron.spwlyrics.domain.LyricWord
import java.util.concurrent.CancellationException

internal object DurationDecoderChecks {
    private const val alphabet = "_abcdefghijklmnopqrstuvwxyz'"
    private val ids = alphabet.withIndex().associate { it.value to it.index }
    private val vocab = ids.mapKeys { if (it.key == '_') "<blank>" else it.key.toString() }

    private fun tensor(labels: String) = labels.map { label ->
        FloatArray(alphabet.length) { if (it == ids.getValue(label)) -0.05f else -12f }
    }.toTypedArray()

    private fun search(labels: String, vararg readings: String) = decodePronunciations(
        tensor(labels), 0, ids, readings.map { AlignmentUnit(it, it) }, 1000, labels.length * 20.0, null,
    )

    fun run() {
        val labels = "_yinhangai_"
        var calls = 0
        val aligner = MmsAligner(vocab = vocab) { calls++; tensor(labels) }
        val (baseline, hits) = aligner.compareWindow(FloatArray(labels.length * 320), 0, "银行A", "zh")
        check(calls == 1 && baseline.words.isNotEmpty())
        check(hits.first().readings == listOf("yin", "hang", "a"))
        check(hits.first().words.joinToString("") { it.text } == "银行A")
        check(pronunciationEdges(listOf(AlignmentUnit("银", "yin"), AlignmentUnit("行", "xing")), 1)
            .first().spelling == "hang")
        // Strong evidence can contradict the lexical hint; the display text never changes.
        val contrary = MmsAligner(vocab = vocab) { tensor("yinxing") }
            .candidates(FloatArray(7 * 320), 0, "银行", "zh")
        check(contrary.first().readings.last() == "xing")
        check(search("im", "i'm").first().words.single().text == "i'm")

        val options = search("_a_x_a_", "a")
        check(options.map { it.words.single().startMs }.containsAll(listOf(1020L, 1100L)))
        check(options.size <= 5 && options.all { it.cost in 0.0..1.0 })
        check(search("a_ab", "a", "b").first().words.size == 2)
        check(search("a__x__b", "a", "b").first().words == listOf(
            LyricWord(1000, 1020, "a"), LyricWord(1120, 1140, "b"),
        ))
        check(search("aa", "a", "a").isEmpty())
        check(search("a_a", "a", "a").first().words.last().startMs == 1040L)
        check(search("a_b", "a", "z", "b").isEmpty())
        check(search("_".repeat(20), "a").isEmpty())
        check(search("a", "q").isEmpty())
        check(search("a".repeat(1601), "a").isEmpty())
        check(search("a".repeat(60) + "bc", "a", "b", "c").first().words.map { it.endMs - it.startMs }
            == listOf(1200L, 20L, 20L))

        val unavailable = MmsAligner(vocab = vocab) { error("No inference expected") }
        check(unavailable.candidates(FloatArray(400), 0, "🎶…").isEmpty())
        check(unavailable.candidates(FloatArray(400), 0, "A привет").isEmpty())
        check(unavailable.candidates(FloatArray(399), 0, "L").isEmpty())
        val invalid = MmsAligner(vocab = vocab) { arrayOf(floatArrayOf(-1f, Float.NaN)) }
        check(runCatching { invalid.candidates(FloatArray(400), 0, "a") }.exceptionOrNull() is IllegalArgumentException)
        val mismatch = MmsAligner(vocab = mapOf("<blank>" to 0, "a" to 9)) { arrayOf(floatArrayOf(-1f, 0f)) }
        check(mismatch.candidates(FloatArray(400), 0, "a").isEmpty())
        var inferred = false
        val cancelled = MmsAligner({ if (inferred) throw CancellationException() }, vocab) {
            inferred = true
            tensor("a")
        }
        check(runCatching { cancelled.candidates(FloatArray(400), 0, "a") }.exceptionOrNull() is CancellationException)
    }
}
