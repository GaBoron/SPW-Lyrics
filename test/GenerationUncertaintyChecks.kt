package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.GenerationSignal
import dev.gaboron.spwlyrics.application.generation.SongCandidate
import dev.gaboron.spwlyrics.application.generation.SongTimeMap
import dev.gaboron.spwlyrics.application.generation.estimateUncertainty
import dev.gaboron.spwlyrics.domain.LyricWord
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.exp

internal object GenerationUncertaintyChecks {
    private val target = AlignmentTarget("ab", 100, 700)

    private fun path(start: Long = 100, middle: Long = 300, end: Long = 700, score: Double = .9,
        window: Int = 1, reading: String = "a") = SongCandidate(
        AcousticMatch(listOf(LyricWord(start, middle, "a"), LyricWord(middle, end, "b")),
            listOf(false, false), 95.0, readings = listOf(reading, "b")),
        score, .95, window,
    )

    private fun compare(targets: List<AlignmentTarget>, rows: List<List<SongCandidate>>, windows: List<Int>? = null) =
        estimateUncertainty(targets, rows, 10_000, SongTimeMap.fit(targets, rows, 10_000, useTimePriors = false),
            windowCounts = windows)

    private fun close(actual: Double, expected: Double) = check(abs(actual - expected) < 1e-8) {
        "Expected $expected, got $actual"
    }

    fun run() {
        val one = listOf(target)
        val certain = compare(one, listOf(listOf(path())))
        val ambiguous = compare(one, listOf(listOf(path(), path(middle = 500, reading = "ei"))))
        val posterior = ambiguous.posteriors.single()
        close(posterior.probabilities.sum() + posterior.unresolved, 1.0)
        check(posterior.boundary(0, end = false).keys == setOf(100L))
        val internal = posterior.boundary(0, end = true)
        check(internal.keys == setOf(300L, 500L))
        close(internal.getValue(300), internal.getValue(500))
        close(internal.values.sum() + posterior.unresolved, 1.0)
        check(ambiguous.rows.single().first().reliability < certain.rows.single().first().reliability)

        // Identical retries neither create extra support nor become independent anchors.
        val duplicate = compare(one, listOf(listOf(path(), path(window = 2, reading = "ei"))))
        close(duplicate.posteriors.single().unresolved, certain.posteriors.single().unresolved)
        close(checkNotNull(duplicate.rows.single().single().windowAgreement), 1.0)
        val missing = compare(one, listOf(listOf(path())), listOf(2))
        close(checkNotNull(missing.rows.single().single().windowAgreement), .5)
        check(missing.rows.single().single().reliability < duplicate.rows.single().single().reliability)
        val silence = GenerationSignal.analyze(FloatArray(16_000), isolated = true)
        val single = listOf(listOf(path()))
        val quiet = estimateUncertainty(one, single, 1_000, SongTimeMap.fit(one, single, 1_000), signal = silence)
        check(quiet.rows.single().single().reliability < certain.rows.single().single().reliability)
        check(quiet.rows.single().single().score == certain.rows.single().single().score)

        // Enumerate this tiny lattice independently. The only paths are skip-all, A, B.
        // A+B remains impossible after an unresolved middle line. A later strong B must
        // lower the marginal of A, not merely lose its own forward probability.
        val rows = listOf(listOf(path(score = .62)), emptyList(), listOf(path(350, 800, 1_000)))
        val sameVoice = compare(listOf(target, target, target), rows).posteriors
        val a = exp((.62 - .30) / .08)
        val b = exp((.90 - .30) / .08)
        close(sameVoice[0].probabilities.single(), a / (1 + a + b))
        close(sameVoice[1].unresolved, 1.0)
        close(sameVoice[2].probabilities.single(), b / (1 + a + b))
        val independent = compare(listOf(target, target, target.copy(voice = "v2")), rows).posteriors
        close(independent[0].probabilities.single(), a / (1 + a))
        close(independent[2].probabilities.single(), b / (1 + b))

        // Two 60ms overlaps can each be translated away, but not both at once with ±40ms slack.
        val chain = listOf(listOf(path()), listOf(path(640, 900, 1240)), listOf(path(1180, 1500, 1780)))
        val support = compare(List(3) { target }, chain).posteriors
        val cost = exp(-(.06 * 60 / 80) / .08)
        val total = 1 + 3 * b + b * b * (1 + 2 * cost)
        close(support[1].probabilities.single(), (b + 2 * b * b * cost) / total)

        // Long songs: naïve products overflow after a few dozen strong rows.
        val long = List(300) { i -> target.copy(startMs = i * 1_000L + 100, endMs = i * 1_000L + 700) }
        val dense = long.map { line -> List(8) { k -> path(line.startMs + k * 5, line.startMs + 200, line.endMs) } }
        val timeline = SongTimeMap.fit(long, dense, 300_000)
        estimateUncertainty(long, dense, 300_000, timeline).posteriors.forEach {
            close(it.probabilities.sum() + it.unresolved, 1.0)
            check(it.unresolved < .01)
        }
        check(runCatching {
            estimateUncertainty(long, dense, 300_000, timeline, checkActive = { throw CancellationException() })
        }.exceptionOrNull() is CancellationException)
    }
}
