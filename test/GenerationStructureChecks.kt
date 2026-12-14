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
        val result = withStructurePriors(targets, paths, signal)
        check(result.last().last().score > result.last().first().score)
        check(result.last().zip(paths.last()).all { (after, before) -> after.score <= before.score })
        val local = listOf(paths.first(), listOf(copied.copy(score = 0.75), performed))
        val strong = withStructurePriors(targets, local, signal).last()
        check(strong.first().score > strong.last().score)
        val ambiguous = listOf(listOf(ref, hit(500, 1150, 1440, 2000, 0.91, 0.80, "来！")), paths.last())
        check(withStructurePriors(targets, ambiguous, signal) == ambiguous)
        check(result.flatten().map { it.match } == paths.flatten().map { it.match })
        check(result.flatten().map { it.reliability } == paths.flatten().map { it.reliability })
        check(withStructurePriors(targets, paths, GenerationSignal.analyze(FloatArray(pcm.size), true)) == paths)
        val duet = listOf(targets.first(), targets.last().copy(voice = "other"))
        check(withStructurePriors(duet, paths, signal) == paths)

        for (ms in 6000..8000 step 500) note(ms, ms + 250, 200)
        val pulse = GenerationSignal.analyze(pcm, isolated = false)
        val steady = hit(6000, 6500, 7000, 8250, 0.68, 0.42)
        val shifted = hit(6000, 6620, 7120, 8250, 0.68, 0.42)
        val rhythm = withStructurePriors(
            listOf(AlignmentTarget("春天来", 6000, 8250)), listOf(listOf(steady, shifted)), pulse,
        ).single()
        check(rhythm.first().score > rhythm.last().score)
        check(rhythm.last().score >= shifted.score - 0.007)
    }
}
