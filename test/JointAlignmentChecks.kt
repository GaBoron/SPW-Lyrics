package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentPreview
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.GenerationSignal
import dev.gaboron.spwlyrics.application.generation.alignJoint
import dev.gaboron.spwlyrics.application.generation.bridgeShortGaps
import dev.gaboron.spwlyrics.application.generation.discountUnsupportedInteriorDrift
import dev.gaboron.spwlyrics.application.generation.learnSongPace
import dev.gaboron.spwlyrics.application.generation.SongCandidate
import dev.gaboron.spwlyrics.application.generation.JointAblations
import dev.gaboron.spwlyrics.domain.LyricWord
import java.util.concurrent.CancellationException

object JointAlignmentChecks {
    fun run() {
        bridgeOnlyWithinContinuousPhrases()
        instrumentalGapDoesNotStretchDraft()
        jointPassPreservesVoiceBoundsAndCompletes()
        simultaneousHintsAndProtectedIntervals()
        cancelledBeforeInference()
        cachedRetryKeepsModelBudget()
        learnedPaceShrinksAndIgnoresUncertainRows()
        completeEvenWhenInferenceBudgetRunsOut()
        refinementPreservesLegalIncumbent()
        weakWideTieDoesNotMoveAnInteriorBoundary()
    }

    private fun bridgeOnlyWithinContinuousPhrases() {
        val words = listOf(
            LyricWord(0, 150, "春"), LyricWord(300, 450, "天，"),
            LyricWord(600, 750, "来"), LyricWord(1_200, 1_400, "了"),
        )
        val pcm = FloatArray(24_000) { (.3 * kotlin.math.sin(it * .09)).toFloat() }
        val continuous = GenerationSignal.analyze(pcm, true) {}
        check(bridgeShortGaps(words, continuous) == listOf(words.first().copy(endMs = 300)) + words.drop(1))
        pcm.fill(0f, 150 * 16, 300 * 16)
        check(bridgeShortGaps(words, GenerationSignal.analyze(pcm, true) {}) == words)
        check(bridgeShortGaps(words, null) == words)
    }

    private fun instrumentalGapDoesNotStretchDraft() {
        val weak = AlignmentTarget("春天来了", 500, 14_000, upperBoundMs = 15_000, explicitEnd = false)
        val explicit = weak.copy(explicitEnd = true)
        fun draft(line: AlignmentTarget) = alignJoint(
            FloatArray(16_000 * 16), listOf(line), false, {}, {},
        ) { _, _, _, _, _, _ -> emptyList() }.single()

        val estimated = draft(weak)
        check(estimated.joinToString("") { it.text } == weak.text)
        check(estimated.first().startMs == weak.startMs && estimated.last().endMs in 4_000..6_000)
        check(draft(explicit).last().endMs == explicit.endMs)
        check(draft(weak.copy(endMs = 4_700)).last().endMs == 4_700L)
    }

    private fun jointPassPreservesVoiceBoundsAndCompletes() {
        val rows = listOf(
            AlignmentTarget("lead", 1_000, 1_500, 900, 2_000, "v1"),
            AlignmentTarget("duet", 1_100, 1_500, 1_000, 2_000, "v2"),
            AlignmentTarget("missing", 2_200, 2_700, 2_100, 2_900, "v1"),
            AlignmentTarget("tail", 3_000, 3_500, 2_900, 3_700, "v1"),
        )
        val count = mutableMapOf<String, Int>()
        val displayed = mutableListOf<AlignmentPreview>()
        val pcm = FloatArray(64_000) // Flat input isolates time-map calibration.
        val words = alignJoint(pcm, rows, isolated = false, checkActive = {}, progress = {}, preview = displayed::add) {
            _, _, text, _, _, _ ->
            if (text == "duet") check(displayed.single().text == "lead") // Live preview before the next inference.
            count[text] = 1 + (count[text] ?: 0)
            val start = when (text) {
                "lead" -> 1_020L
                "duet" -> 1_140L
                "tail" -> 3_020L
                else -> return@alignJoint emptyList()
            }
            listOf(
                AcousticMatch(listOf(LyricWord(start, start + 420, text)), listOf(false), 96.0, cost = .08),
                // A higher-scoring, out-of-window edge cannot override a protected bound.
                AcousticMatch(listOf(LyricWord(start - 600, start + 510, text)), listOf(false), 99.0, cost = .01),
            )
        }
        check(listOf(0, 1, 3).map { words[it].single().startMs } == listOf(1_020L, 1_140L, 3_020L))
        val filled = words[2].single()
        check(filled.text == "missing" && filled.startMs in 2100L..2300L && filled.endMs in 2600L..2800L)
        check(words[0].single().endMs > words[1].single().startMs)
        check(count.getValue("lead") == 1 && count.getValue("tail") == 1 && count.getValue("missing") in 1..2)
        check(displayed.associateBy { it.index }.values.map { it.words } == words)
    }

    private fun simultaneousHintsAndProtectedIntervals() {
        val lines = listOf(
            AlignmentTarget("I feel it rising within me", 100, 1300, 100, 1700, "a"),
            AlignmentTarget("唱  123！", 100, 1300, 100, 1700, "a"),
            AlignmentTarget("副歌", 100, 1300, 100, 1700, "b"),
            AlignmentTarget("🫶", 1850, 2200, 1800, 2000, "a"),
        )
        var estimated = emptyList<Int>()
        val result = alignJoint(FloatArray(32000), lines, false, {}, {}, onEstimated = { estimated = it }) {
            _, _, _, _, _, _ -> emptyList()
        }
        check(estimated == lines.indices.toList())
        check(result.map { it.size } == listOf(6, 2, 2, 1))
        result.forEachIndexed { index, words ->
            val line = lines[index]
            check(words.joinToString("") { it.text } == line.text)
            check(words.first().startMs >= line.lowerBoundMs && words.last().endMs <= line.upperBoundMs)
            check(words.all { it.startMs < it.endMs })
            check(words.zipWithNext().all { (left, right) -> left.endMs <= right.startMs })
        }
        check(result[0].last().endMs <= result[1].first().startMs)
        check(result[2].first().startMs == 100L && result[2].last().endMs == 1300L)
        check(result[3].single().endMs == 2000L)
    }

    private fun cachedRetryKeepsModelBudget() {
        val line = AlignmentTarget("lead", 1_000, 1_500, 900, 1_900, "v1")
        var modelCalls = 0
        var decodes = 0
        val rows = alignJoint(FloatArray(40_000), listOf(line), isolated = false, checkActive = {}, progress = {},
            prepareWindow = { _, _, text ->
                modelCalls++
                val decode: dev.gaboron.spwlyrics.application.generation.AlignmentWindowDecoder = { onset, _, _, _ ->
                    decodes++
                    if (onset != null) emptyList()
                    else listOf(AcousticMatch(listOf(LyricWord(1_020, 1_450, text)), listOf(false), 96.0, cost = .05))
                }
                decode
            }) { _, _, _, _, _, _ -> error("Unexpected fallback inference") }
        check(modelCalls == 1 && decodes in 2..3 && rows.single().single().startMs == 1_020L)
    }

    private fun learnedPaceShrinksAndIgnoresUncertainRows() {
        val targets = (0..24).map { i -> AlignmentTarget("a", 1_000L * i, 1_000L * i + 250, voice = "v1") }
        val timings = targets.mapIndexed { i, target ->
            listOf(LyricWord(target.startMs, target.startMs + if (i < 12) 150 else 56, "a"))
        }
        val candidates = timings.mapIndexed { i, words ->
            listOf(SongCandidate(AcousticMatch(words, listOf(false), 98.0, listOf("a"), .08), .92,
                if (i < 12) .9 else .3))
        }
        val pace = learnSongPace(targets, candidates, timings, null)
        check(pace.tempoAt(targets.first()) in 1.15..1.50)
        check(pace.tempoAt(targets.first().copy(voice = "v2")) in 1.10..1.40)
        check(learnSongPace(targets, candidates, List(targets.size) { emptyList() }, null).tempoAt(targets.first()) == 1.0)

        // Each gap must have two reliable endpoints on the chosen path. A rejected
        // alternative with a different release cannot make the next phrase reliable.
        val sample = targets.take(10)
        val selected = timings.take(10)
        val silence = GenerationSignal.analyze(FloatArray(10 * 16_000), isolated = true)
        check(learnSongPace(sample, candidates.take(10), selected, silence).pausePadAt(sample.first()) > 0)
        val disputed = sample.indices.map { i ->
            val hit = candidates[i].single()
            val word = selected[i].single()
            if (i % 2 == 0) listOf(hit) else listOf(
                hit.copy(reliability = .3),
                hit.copy(match = hit.match.copy(words = listOf(word.copy(endMs = word.endMs + 20)))),
            )
        }
        check(learnSongPace(sample, disputed, selected, silence).pausePadAt(sample.first()) == 0L)
    }

    private fun completeEvenWhenInferenceBudgetRunsOut() {
        val lines = List(48) { i ->
            AlignmentTarget("missing", 1_000L * i + 500, 1_000L * i + 900, voice = "v1")
        }
        var evidenceCalls = 0
        val result = alignJoint(FloatArray(50 * 16_000), lines, isolated = false, checkActive = {}, progress = {},
            ablations = JointAblations(signals = false)) { _, _, _, _, _, _ ->
            evidenceCalls++
            emptyList()
        }
        check(result.size == lines.size && result.indices.all {
            result[it].single() == LyricWord(lines[it].startMs, lines[it].endMs, "missing")
        })
        check(evidenceCalls in (lines.size + 1)..(lines.size + 12))
    }

    private fun refinementPreservesLegalIncumbent() {
        val targets = listOf(AlignmentTarget("A", 1_000, 1_500), AlignmentTarget("B", 1_600, 2_000))
        var decodes = 0
        val words = alignJoint(FloatArray(48_000), targets, isolated = false, checkActive = {}, progress = {},
            ablations = JointAblations(signals = false, structure = false, rhythm = false),
            prepareWindow = { _, start, text ->
                fun hit(a: Long, b: Long, score: Double) =
                    AcousticMatch(listOf(LyricWord(a, b, text)), listOf(false), score * 100, cost = 1 - score)
                val decode: dev.gaboron.spwlyrics.application.generation.AlignmentWindowDecoder = { _, _, _, _ ->
                    when {
                        text == "A" -> listOf(hit(1_000, 1_500, .97))
                        start == 0L -> emptyList()
                        decodes++ == 0 -> listOf(hit(1_600, 2_000, .52))
                        else -> List(5) { i -> hit(1_200 + i * 20L + decodes * 3, 1_900, .65) }
                    }
                }
                decode
            })
        check(decodes > 1 && words.map { it.single().startMs } == listOf(1_000L, 1_600L))
    }

    private fun weakWideTieDoesNotMoveAnInteriorBoundary() {
        fun candidate(at: Long, score: Double, window: Int, agreement: Double, keep: Boolean = false): SongCandidate {
            val words = listOf(LyricWord(100, 200, "A"), LyricWord(at, at + 200, "B"), LyricWord(2_000, 2_200, "C"))
            return SongCandidate(AcousticMatch(words, listOf(false, false, false), 80.0), score, .65,
                window = window, windowAgreement = agreement, incumbent = keep)
        }
        val base = candidate(1_400, .617, 1, .439, true)
        val ambiguous = candidate(300, .627, 2, .418)
        val strong = candidate(300, .710, 2, .418)
        val corroborated = candidate(300, .627, 2, .65)
        val scored = discountUnsupportedInteriorDrift(listOf(base, ambiguous, strong, corroborated))
        check(scored[1].score < base.score && scored[2] == strong && scored[3] == corroborated)
    }

    private fun cancelledBeforeInference() {
        val failure = runCatching {
            alignJoint(FloatArray(64_000), listOf(AlignmentTarget("line", 1_000, 1_500)),
                isolated = true, checkActive = { throw CancellationException() }, progress = {}) {
                _, _, _, _, _, _ -> error("Cancellation must reach audio analysis before model inference")
            }
        }.exceptionOrNull()
        check(failure is CancellationException)
    }
}
