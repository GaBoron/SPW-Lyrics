package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.AlignmentPreview
import dev.gaboron.spwlyrics.application.generation.VocalEnvelope
import dev.gaboron.spwlyrics.application.generation.alignVocals
import dev.gaboron.spwlyrics.application.generation.processAlignment
import dev.gaboron.spwlyrics.application.generation.smoothSyllables
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.codec.TtmlXmlDocument
import dev.gaboron.spwlyrics.codec.alignedTtml
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsSource

internal object GenerationTimingChecks {
    fun run() {
        offsetAndSilence()
        independentRetries()
        learnOnsetsAndPreview()
        sustainAndConfidence()
        neighbouringVocals()
        smoothAndSnap()
        ttmlProjection()
    }

    private fun envelope(vararg audible: IntRange, noise: Float = 0.002f) =
        FloatArray(600) { i -> if (audible.any { i in it }) 0.25f else noise }

    private fun offsetAndSilence() {
        val targets = listOf(AlignmentTarget("你", 1000, 3000), AlignmentTarget("好", 4000, 6000))
        val rms = VocalEnvelope(envelope(110..209, 260..359), 20)
        check(rms.estimateOffset(targets) == 1200L)
        check(VocalEnvelope(envelope(0..599), 20).estimateOffset(targets) == 0L)
        val vocals = VocalEnvelope(envelope(150..249), 20)
        check(vocals.trim(0, 8000) == 2700L..5400L)
        check(VocalEnvelope(envelope(150..249, noise = 0.08f), 20).trim(0, 8000) == 0L..8000L)
        val samples = FloatArray(16_000 * 12) { if (it / 320 in 150..249) 0.25f else 0.002f }
        check(VocalEnvelope.fromPcm(samples, 20) {}.trim(0, 8000) == 2700L..5400L)
    }

    private fun independentRetries() {
        val lines = listOf(AlignmentTarget("第一", 1000, 2500), AlignmentTarget("第二", 3200, 4500))
        val windows = mutableListOf<Long>()
        val result = alignVocals(FloatArray(160000), lines, false, {}, {}) { samples, start, text, _ ->
            windows += start
            val weak = text == "第一" && samples.size < 4_000 * 16
            val words = when {
                weak -> listOf(LyricWord(300, 315, "第"), LyricWord(320, 335, "一"))
                text == "第一" -> listOf(LyricWord(900, 1500, "第"), LyricWord(1500, 4800, "一"))
                else -> listOf(LyricWord(3300, 3600, "第"), LyricWord(3600, 3900, "二"))
            }
            AcousticMatch(words, emptyList(), if (weak) 42.0 else 92.0)
        }
        check(windows == listOf(200L, 0L, 2400L))
        check(result.first().first().startMs == 900L)
        check(result.first().last().endMs == result.last().first().startMs)
    }

    private fun learnOnsetsAndPreview() {
        val lines = List(5) { i ->
            val start = 1000L + 2000L * i
            AlignmentTarget("歌词", start, start + 1200)
        }
        val previews = mutableListOf<AlignmentPreview>()
        val windows = mutableListOf<Long>()
        // A single outlier must not pull the median away from the shared 300 ms delay.
        val errors = listOf(300L, -700L, 300L, 300L, 300L)
        alignVocals(FloatArray(12 * 16000), lines, false, {}, {}, previews::add) { _, start, _, onset ->
            check(onset == start + 800)
            val i = windows.size
            windows += start
            val first = lines[i].startMs + errors[i]
            AcousticMatch(listOf(LyricWord(first, first + 160, "歌"), LyricWord(first + 160, first + 360, "词")),
                emptyList(), 90.0)
        }
        check(windows == listOf(200L, 2200L, 4200L, 6500L, 8500L))
        check(previews.map { it.index } == lines.indices.toList())
        check(previews.all { it.count == 5 && it.text == "歌词" && it.words.map(LyricWord::text) == listOf("歌", "词") })
    }

    private fun sustainAndConfidence() {
        val rms = VocalEnvelope(envelope(25..129, 153..229), 20)
        val matches = listOf(
            AcousticMatch(
                listOf(
                    LyricWord(500, 540, "好"), LyricWord(660, 740, "久"), LyricWord(900, 2100, "不"),
                    LyricWord(2200, 2400, "见 "), LyricWord(3050, 3110, "飞"), LyricWord(3250, 4100, "近"),
                ),
                listOf(false, false, false, true, false, false), 90.0,
            ),
            AcousticMatch(listOf(LyricWord(4700, 5300, "你"), LyricWord(5200, 5100, "好")), emptyList(), 80.0),
        )
        val lines = listOf(AlignmentTarget("好久不见 飞近", 500, 4500), AlignmentTarget("你好", 4700, 5500))
        val (words, repaired) = processAlignment(lines, matches, 12_000, rms)
        check(rms.confidence(words, 90.0) == 92.8)
        check(words[0].startMs == 500L && words.last().endMs == 4600L)
        check(words[3].endMs == 2600L && words[4].startMs == 3050L)
        check(words.all { it.endMs - it.startMs >= 100 })
        check(words.zipWithNext().filterIndexed { i, _ -> i != 3 }.all { (a, b) -> a.endMs == b.startMs })
        check(repaired[0].endMs <= repaired[1].startMs && repaired[0].endMs < repaired[1].endMs)
    }

    private fun neighbouringVocals() {
        val line = AlignmentTarget("你好", 0, 5500, lowerBoundMs = 1200, upperBoundMs = 3300)
        val match = AcousticMatch(listOf(LyricWord(900, 1600, "你"), LyricWord(2100, 3600, "好")), emptyList(), 88.0)
        val row = processAlignment(
            listOf(line), listOf(match), 12_000,
            VocalEnvelope(envelope(10..279), 20), VocalEnvelope(envelope(10..500), 10),
        ).single()
        check(row.first().startMs == 1200L)
        check(row.last().endMs == 3300L)
    }

    private fun smoothAndSnap() {
        val cells = mutableListOf(LyricWord(0, 300, "一"), LyricWord(300, 320, "二"), LyricWord(320, 900, "三"))
        smoothSyllables(cells, listOf(false, true, false))
        check(cells[1].startMs == 215L && cells[0].endMs == 215L && cells[2].startMs == 320L)
        val isolated = VocalEnvelope(envelope(115..229, 320..449), 10)
        val first = LyricWord(1000, 1500, "如")
        check(isolated.onset(first) == 1140L)
        check(isolated.onset(first.copy(startMs = 1150)) == 1150L)
        check(isolated.onset(LyricWord(3000, 3500, "那")) == 3190L)
        check(VocalEnvelope(envelope(115..229, noise = 0.08f), 10).onset(first) == 1000L)
    }

    private fun ttmlProjection() {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
                xmlns:i="http://music.apple.com/lyric-ttml-internal" xmlns:x="urn:extra">
              <head><metadata><x:note>original</x:note><i:translation><i:text for="A">你好</i:text></i:translation></metadata></head>
              <body><div>
                <p begin="5s" end="6s" i:key="B">Hello   world</p>
                <p begin="0s" end="0.5s" ttm:role="x-credit">作词：甲</p>
                <p begin="1s" dur="3s" i:key="A" ttm:agent="v2"><span style="s">Hel<span ttm:role="x-rt">ruby</span></span>lo world<span ttm:role="x-bg" begin="1s" end="4s">哦</span><span ttm:role="x-roman" begin="1s" end="3s">hello</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val original = TtmlCodec().parse(raw, LyricsSource.LOCAL)
        val updated = original.copy(lines = original.lines.map { line ->
            if (line.sourceCredit || line.background) line else {
                val start = line.startMs!! + 100
                line.copy(startMs = start, endMs = start + 800, words = listOf(
                    LyricWord(start, start + 500, "Hello "), LyricWord(start + 500, start + 800, "world"),
                ))
            }
        })
        val result = alignedTtml(original, updated)
        val xml = TtmlXmlDocument.parse(result)
        check(xml.getElementsByTagNameNS("urn:extra", "note").item(0).textContent == "original")
        check("ruby" in result && "style=\"s\"" in result && "dur=\"3s\"" !in result)
        val parsed = TtmlCodec().parse(result, LyricsSource.LOCAL)
        val first = parsed.lines.single { it.agent == "v2" && !it.background }
        check(first.text == "Hello world" && first.translation == "你好" && first.romanization == "hello")
        check(first.words.first().startMs == 1100L && first.words.last().endMs == 1900L)
        check(first.words[0].endMs == first.words[1].startMs && first.words[1].endMs == 1600L)
        check(parsed.lines.single { it.background }.endMs == 4000L && first.endMs == 4000L)
        check(parsed.lines.single { it.sourceCredit }.text == "作词：甲")
        check(TtmlEditCodec.openRaw(result).lines.first().text == "Hello   world")
        check(parsed.lines.last().words[0].startMs == 5100L)
        val wrong = updated.copy(lines = updated.lines.map { it.copy(words = listOf(LyricWord(0, 10, "错误"))) })
        check(runCatching { alignedTtml(original, wrong) }.isFailure)
    }
}
