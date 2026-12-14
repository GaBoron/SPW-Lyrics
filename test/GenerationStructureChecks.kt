package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.GenerationSignal
import dev.gaboron.spwlyrics.application.generation.SongCandidate
import dev.gaboron.spwlyrics.application.generation.withStructurePriors
import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.PI
import kotlin.math.sin

internal object GenerationStructureChecks {
    fun run() {
        val pcm = FloatArray(16 * 9000)
        fun note(start: Int, end: Int, hz: Int) {
            for (i in start * 16 until end * 16) pcm[i] = (0.25 * sin(2 * PI * hz * i / 16000)).toFloat()
        }
        note(500, 830, 200)
        note(950, 1210, 300)
        note(1440, 2000, 225)
        note(3500, 3980, 200)
        note(4100, 4340, 300)
        note(4490, 5000, 225)
        val signal = GenerationSignal.analyze(pcm, isolated = true)
        val targets = listOf(AlignmentTarget("春天来！", 500, 2000), AlignmentTarget("春天来", 3500, 5000))

        fun hit(
            a: Long, b: Long, c: Long, d: Long, score: Double, reliability: Double, tail: String = "来",
        ): SongCandidate {
            val words = listOf(LyricWord(a, b, "春"), LyricWord(b, c, "天"), LyricWord(c, d, tail))
            return SongCandidate(AcousticMatch(words, emptyList(), 85.0), score, reliability)
        }
        val ref = hit(500, 950, 1440, 2000, 0.93, 0.90, "来！")
        // Delayed second syllable. A linear copy has the same phrase duration but disagrees with the contour.
        val copied = hit(3500, 3950, 4440, 5000, 0.70, 0.50)
        val performed = hit(3500, 4100, 4490, 5000, 0.70, 0.50)
        val paths = listOf(listOf(ref), listOf(copied, performed))
        check(withStructurePriors(targets, paths, signal, repeats = false, rhythm = false) == paths)
        val result = withStructurePriors(targets, paths, signal, rhythm = false)
        check(result.last().last().score > result.last().first().score)
        check(result.last().zip(paths.last()).all { (after, before) -> after.score <= before.score })
        val local = listOf(paths.first(), listOf(copied.copy(score = 0.75), performed))
        val strong = withStructurePriors(targets, local, signal).last()
        check(strong.first().score > strong.last().score)
        val ambiguous = listOf(listOf(ref, hit(500, 1150, 1440, 2000, 0.91, 0.80, "来！")), paths.last())
        check(withStructurePriors(targets, ambiguous, signal, rhythm = false) == ambiguous)
        check(result.flatten().map { it.match } == paths.flatten().map { it.match })
        check(result.flatten().map { it.reliability } == paths.flatten().map { it.reliability })
        check(withStructurePriors(targets, paths, GenerationSignal.analyze(FloatArray(pcm.size), true)) == paths)
        val duet = listOf(targets.first(), targets.last().copy(voice = "other"))
        check(withStructurePriors(duet, paths, signal, rhythm = false) == paths)

        // E01: the matching next line identifies a passage, not just an isolated refrain.
        fun neighbour(start: Long) = listOf(
            SongCandidate(AcousticMatch(listOf(LyricWord(start, start + 450, "风")), emptyList(), 80.0), 0.8, 0.7),
        )
        val repeated = listOf(targets.first(), AlignmentTarget("风", 2100, 2550),
            targets.last(), AlignmentTarget("风", 5100, 5550))
        val passage = withStructurePriors(
            repeated, listOf(paths.first(), neighbour(2100), paths.last(), neighbour(5100)), signal, rhythm = false,
        )
        check(passage[2].first().score < result.last().first().score)

        // E07: the three attacks do not establish a beat, but preserve uneven local intervals.
        val irregular = withStructurePriors(targets, paths, signal, repeats = false).last()
        check(irregular.last().score > irregular.first().score)

        // E05: same rhythmic shape, incompatible melody. Reduces or removes the transfer.
        note(3500, 3980, 330)
        note(4100, 4340, 180)
        note(4490, 5000, 170)
        val different = withStructurePriors(targets, paths, GenerationSignal.analyze(pcm, true), rhythm = false)
        check(different.last().first().score > result.last().first().score)
        // E02: equal text and duration cannot turn a single continuous tone into a matching refrain.
        note(3500, 5000, 200)
        check(withStructurePriors(targets, paths, GenerationSignal.analyze(pcm, true), rhythm = false) == paths)

        // E06: five periodic attacks, three sung units. Only the pulse term is applicable.
        for (ms in 6000..8000 step 500) note(ms, ms + 300, 200)
        val pulse = GenerationSignal.analyze(pcm, isolated = false)
        val steady = hit(6000, 6500, 7000, 8250, 0.68, 0.42)
        val shifted = hit(6000, 6620, 7120, 8250, 0.68, 0.42)
        val rhythm = withStructurePriors(
            listOf(AlignmentTarget("春天来", 6000, 8250)), listOf(listOf(steady, shifted)), pulse,
        ).single()
        check(rhythm.first().score > rhythm.last().score)
        check(rhythm.last().score >= shifted.score - 0.007)

        // E08: two attacks, no beat or interval template. Prefer the gap covering the measured pause.
        pcm.fill(0f)
        note(500, 1100, 210)
        note(1600, 2100, 210)
        val full = hit(500, 800, 1600, 2100, 0.6, 0.5)
        val short = full.copy(match = full.match.copy(words = full.match.words.mapIndexed { i, word ->
            if (i == 1) word.copy(endMs = 1100) else word
        }))
        val phrase = withStructurePriors(
            listOf(AlignmentTarget("春天来", 500, 2100)), listOf(listOf(full, short)), GenerationSignal.analyze(pcm, true),
        ).single()
        check(phrase.last().score > phrase.first().score)

        // E04: equal absolute boundary errors on the middle unit. One proposal translates
        // the syllable, the other halves its duration and distorts the sung proportions.
        pcm.fill(0f)
        for (ms in listOf(300, 800, 1300, 2300, 2800, 3300)) note(ms, ms + 300, 210)
        val source = listOf(LyricWord(300, 600, "春"), LyricWord(800, 1100, "天"), LyricWord(1300, 1600, "来！"))
        val anchor = ref.copy(match = ref.match.copy(words = source))
        fun middle(end: Long): SongCandidate {
            val words = listOf(LyricWord(2300, 2600, "春"), LyricWord(2875, end, "天"), LyricWord(3300, 3600, "来"))
            return performed.copy(match = performed.match.copy(words = words))
        }
        val durations = withStructurePriors(
            listOf(AlignmentTarget("春天来！", 300, 1600), AlignmentTarget("春天来", 2300, 3600)),
            listOf(listOf(anchor), listOf(middle(3025), middle(3175))), GenerationSignal.analyze(pcm, true),
            rhythm = false,
        ).last()
        check(durations.last().score > durations.first().score)
    }
}
