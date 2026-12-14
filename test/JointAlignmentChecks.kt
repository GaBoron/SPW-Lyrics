package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentPreview
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.alignJoint
import dev.gaboron.spwlyrics.domain.LyricWord
import java.util.concurrent.CancellationException

object JointAlignmentChecks {
    fun run() {
        jointPassPreservesVoiceBoundsAndAbstains()
        cancelledBeforeInference()
    }

    private fun jointPassPreservesVoiceBoundsAndAbstains() {
        val rows = listOf(
            AlignmentTarget("lead", 1_000, 1_500, 900, 2_000, "v1"),
            AlignmentTarget("duet", 1_100, 1_500, 1_000, 2_000, "v2"),
            AlignmentTarget("missing", 2_200, 2_700, 2_100, 2_900, "v1"),
            AlignmentTarget("tail", 3_000, 3_500, 2_900, 3_700, "v1"),
        )
        val count = mutableMapOf<String, Int>()
        val displayed = mutableListOf<AlignmentPreview>()
        val pcm = FloatArray(64_000) // Flat input: do not let an energy prior create timings.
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
        check(words.map { it.firstOrNull()?.startMs } == listOf(1_020L, 1_140L, null, 3_020L))
        check(words[0].single().endMs > words[1].single().startMs)
        check(count.getValue("lead") == 1 && count.getValue("tail") == 1 && count.getValue("missing") in 1..2)
        check(displayed.map { it.words } == words)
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
