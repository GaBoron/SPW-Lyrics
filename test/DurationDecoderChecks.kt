package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AlignmentPronunciation
import dev.gaboron.spwlyrics.application.generation.AlignmentUnit
import dev.gaboron.spwlyrics.application.generation.Dwell
import dev.gaboron.spwlyrics.application.generation.SyllableShape
import dev.gaboron.spwlyrics.application.generation.repeatAttacks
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

    private fun variantsAndGaps() {
        // Unreachable spellings must not inherit a path from a previous phone or word.
        val units = listOf(AlignmentUnit("A", "abc", "z"), AlignmentUnit("B", "xyz", "d"), AlignmentUnit("C", "ef", "z"))
        val paths = decodePronunciations(tensor("abc_d_ef"), 0, ids, units, 0, 160.0, null, completeLine = true)
        check(paths.isNotEmpty() && paths.all { it.readings == listOf("abc", "d", "ef") })
        check(decodePronunciations(tensor("abc_d___"), 0, ids, units, 0, 160.0, null, completeLine = true).isEmpty())

        val mixed = AlignmentPronunciation.units("今日 かな", "auto")
        check(pronunciationEdges(mixed, 0).map { it.spelling }.containsAll(listOf("kyou", "jinri")))
        check(AlignmentPronunciation.units("今日 かな", "ja").first().alternate == null)
        check(!AlignmentUnit("🎵 歌", "ge").pauseAfter)
        check(AlignmentUnit("歌， ", "ge").phraseBreak)
        check(!AlignmentUnit("歌 ", "ge").phraseBreak)

        val reduced = MmsAligner(vocab = vocab) { tensor("gon_na") }
        val samples = FloatArray(6 * 320)
        val words = reduced.candidates(samples, 0, "going to").first()
        check(words.readings == listOf("gon", "na"))
        check(words.words.map { it.text } == listOf("going ", "to"))
        check(reduced.candidates(samples, 0, "going to", useVariants = false).isEmpty())
        check(reduced.candidates(samples, 0, "going, to").isEmpty())
        check(search("faly", "fall", "y").first().readings == listOf("fal", "y"))
        check(search("be_it", "be", "it").first().readings == listOf("be", "it"))

        val attacks = intArrayOf(2, 2, 0, 2, 2, 3, 0, 3)
        val times = longArrayOf(0, 20, 40, 60, 80, 100, 120, 700, 720)
        check(repeatAttacks(attacks, 0, times).withIndex().filter { it.value }.map { it.index } == listOf(3, 4))
        check(search("a_a_b", "a", "b").first().words.map { it.text } == listOf("a", "b"))
    }

    private fun durations() {
        fun cost(c: Char) = Dwell.of(c).continuation(150.0, 200.0, 0.0)
        check(cost('t') > cost('s') && cost('s') > cost('m') && cost('m') > cost('a'))
        check(Dwell.of('i').continuation(700.0, 900.0, 1.0) == 0.0)
        val shape = SyllableShape("ta")
        check(shape.cost(200, 200, 20, 1.0, 1.0) > shape.cost(200, 200, 150, 1.0, 1.0))
        val short = shape.cost(40, 40, 25, 1.0, 1.0)
        check(short > shape.cost(40, 40, 25, 0.65, 1.0))
        check(short > shape.cost(40, 40, 25, 1.0, 15.0))
        check(shape.cost(1300, 1300, 1220, 1.0, 1.0) == 0.0)

        // With identical peaks prefer continuity, unless the original punctuation permits a rest.
        val labels = "_a____a_b_"
        fun hit(first: String, duration: Boolean = true) = decodePronunciations(
            tensor(labels), 0, ids, listOf(AlignmentUnit(first, "a"), AlignmentUnit("b", "b")),
            0, labels.length * 20.0, null, useDuration = duration,
        ).first().words.first().startMs
        check(hit("a") == 120L)
        check(hit("a，") == 20L && hit("a", duration = false) == 20L)
        check(search(labels, "ab").first().words.first().startMs == 1120L)
    }

    private fun sharedWindow() {
        var calls = 0
        val labels = "_a" + "_".repeat(38) + "a_"
        val aligner = MmsAligner(vocab = vocab) { calls++; tensor(labels) }
        val decode = aligner.prepareWindow(FloatArray(labels.length * 320), 100, "a")
        val early = decode(120, null, 1.0, null)
        val late = decode(900, null, 0.8, null)
        check(early.first().words.single().startMs == 120L)
        check(late.first().words.single().startMs == 900L)
        check(early == decode(120, null, 1.0, null) && calls == 1)
        val alternatives = search("_a".repeat(8), "a")
        check(alternatives.size == 5 && alternatives.distinctBy { it.words }.size == 5)
    }

    private fun sparsePosteriors() {
        // Every frame prefers blank; a syllable can still stand out among the other labels.
        val frames = Array(50) { FloatArray(alphabet.length) { if (it == 0) -0.08f else -10f } }
        frames[5][ids.getValue('a')] = -1.5f
        frames[20][ids.getValue('a')] = -2.5f
        frames[22][ids.getValue('b')] = -4f
        val samples = FloatArray(16_000)
        var count = 0
        val aligner = MmsAligner(vocab = vocab) { count++; frames }
        val prepared = aligner.prepareWindow(samples, 0, "a b")
        val seed = prepared(null, null, 1.0, 360L..600L)
        check(count == 1 && seed.any { it.words.first().startMs == 100L })
        check(seed.any { it.words.first().startMs == 400L && it.words.last().endMs == 460L })
        check(seed.all { it.confidence in 0.0..100.0 && it.cost in 0.0..1.0 })
        check(aligner.candidates(samples, 0, "a z b", expectedRange = 100L..500L).isEmpty())
        val flat = MmsAligner(vocab = vocab) {
            Array(50) { FloatArray(alphabet.length) { if (it == 0) -0.4f else -5f } }
        }
        check(flat.candidates(samples, 0, "a b", expectedRange = 100L..500L).isEmpty())
    }

    private fun orderedEvidence() {
        // Equal marginal peaks are less persuasive if arbitrary permutations fit just as well.
        fun score(letters: String, text: String, ambiguous: Boolean): Double {
            val frames = Array(letters.length * 2) { t ->
                FloatArray(alphabet.length) { i ->
                    when {
                        i == 0 -> -0.05f
                        t % 2 == 0 && (alphabet[i] == letters[t / 2] || ambiguous && alphabet[i] in letters) -> -5.5f
                        else -> -12f
                    }
                }
            }
            val hit = MmsAligner(vocab = vocab) { frames }.candidates(FloatArray(frames.size * 320), 0, text).first()
            check(hit.words.joinToString("") { it.text } == text)
            if (!ambiguous) check(hit.readings.joinToString("") == letters)
            return hit.confidence
        }
        check(score("abcdef", "abcdef", true) < 30)
        check(score("abcdef", "abcdef", false) > 50)
        check(score("yinhang", "银行", false) > 50)
    }

    fun run() {
        orderedEvidence()
        sparsePosteriors()
        variantsAndGaps()
        durations()
        sharedWindow()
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
        check(options.take(2).map { it.words.single().startMs } == listOf(1020L, 1100L))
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
