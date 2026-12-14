package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AlignmentPronunciation
import dev.gaboron.spwlyrics.application.generation.MmsAligner
import dev.gaboron.spwlyrics.domain.LyricWord
import java.util.concurrent.CancellationException

internal object MmsAlignmentChecks {
    fun run() {
        readings()
        repeatedSymbols()
        onsetPrior()
        vocabularyOrder()
        uncertainWindows()
        cancellation()
    }

    private fun readings() {
        val zh = AlignmentPronunciation.units("你好 世，界！")
        check(zh.map { it.text } == listOf("你", "好 ", "世，", "界！"))
        check(zh.map { it.reading } == listOf("ni", "hao", "shi", "jie"))
        check(zh.map { it.pauseAfter } == listOf(false, true, true, true))
        check(AlignmentPronunciation.units("绿女").map { it.reading } == listOf("lu", "nu"))
        check(AlignmentPronunciation.units("今日", "ja").single().reading == "kyou")
        check(AlignmentPronunciation.units("今日", "zh").map { it.reading } == listOf("jin", "ri"))
        val mixed = "🎶 歌ってbeautiful사랑해 I’m café！"
        val units = AlignmentPronunciation.units(mixed, "auto")
        check(units.joinToString("") { it.text } == mixed)
        check(units.map { it.reading } == listOf("uta", "tte", "beautiful", "sa", "rang", "hae", "i'm", "cafe"))
        check(AlignmentPronunciation.units("しゃ きった").map { it.reading } == listOf("sha", "ki", "tta"))
    }

    private fun repeatedSymbols() {
        val frames = Array(12) { i ->
            if (i in 2..3 || i in 6..8) floatArrayOf(-4f, -0.05f) else floatArrayOf(-0.02f, -8f)
        }
        val aligner = MmsAligner(vocab = mapOf("<blank>" to 0, "l" to 1)) { frames }
        val result = aligner.align(FloatArray(12 * 320), 1_000, "L L")
        check(result.words == listOf(LyricWord(1040, 1080, "L "), LyricWord(1120, 1180, "L")))
        check(result.pauseAfter == listOf(true, false) && result.confidence == 98.6)
    }

    private fun onsetPrior() {
        // Two very similar hits. A line cue breaks the tie, but cannot outweigh a clear hit.
        val frames = Array(60) { floatArrayOf(0f, -12f) }
        frames[5] = floatArrayOf(-2.1f, -0.1f)
        frames[45] = floatArrayOf(-2f, -0.1f)
        val aligner = MmsAligner(vocab = mapOf("<blank>" to 0, "l" to 1)) { frames }
        val samples = FloatArray(60 * 320)
        check(aligner.align(samples, 1000, "L").words.single().startMs == 1100L)
        check(aligner.align(samples, 1000, "L", expectedOnsetMs = 1900).words.single().startMs == 1900L)
        frames[5] = floatArrayOf(-10f, 0f)
        check(aligner.align(samples, 1000, "L", expectedOnsetMs = 1900).words.single().startMs == 1100L)
    }

    private fun vocabularyOrder() {
        // Synthetic model with nonzero blank ID; unlike identical neighbours, n/i can touch.
        val vocab = mapOf("n" to 2, "i" to 0, "<blank>" to 1, "'" to 3)
        val frames = intArrayOf(1, 2, 0, 0, 1, 0, 3, 2, 1).map { hit ->
            FloatArray(vocab.size) { if (it == hit) -0.1f else -12f }
        }.toTypedArray()
        val match = MmsAligner(vocab = vocab) { frames }.align(FloatArray(9 * 320), 0, "你，I’n")
        check(match.words == listOf(LyricWord(20, 80, "你，"), LyricWord(100, 160, "I’n")))
        check(match.confidence == 97.2)
    }

    private fun uncertainWindows() {
        val vocab = mapOf("<blank>" to 0, "l" to 1)
        val unavailable = MmsAligner(vocab = vocab) { error("Should not run the model") }
        check(unavailable.align(FloatArray(399), 0, "L").confidence < 58.0)
        check(unavailable.align(FloatArray(1600), 0, "🎵…").words.single().text == "🎵…")
        val noBlank = MmsAligner(vocab = vocab) { Array(2) { floatArrayOf(-1f, 0f) } }
        val result = noBlank.align(FloatArray(640), 10, "L L")
        check(result.confidence < 58.0 && result.words == listOf(LyricWord(10, 30, "L "), LyricWord(30, 50, "L")))
        val invalid = MmsAligner(vocab = vocab) { arrayOf(floatArrayOf(-1f, Float.NaN)) }
        check(runCatching { invalid.align(FloatArray(1600), 0, "L") }.exceptionOrNull() is IllegalArgumentException)
    }

    private fun cancellation() {
        var running = false
        val aligner = MmsAligner({ if (running) throw CancellationException() }, mapOf("<blank>" to 0, "l" to 1)) {
            running = true
            Array(160) { floatArrayOf(-1f, 0f) }
        }
        check(runCatching { aligner.align(FloatArray(160 * 320), 0, "L L") }.exceptionOrNull() is CancellationException)
    }
}
