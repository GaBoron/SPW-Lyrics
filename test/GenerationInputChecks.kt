package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.codec.alignmentRows
import dev.gaboron.spwlyrics.codec.alignedTtml
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.integration.generationengine.GenerationInput

internal object GenerationInputChecks {
    fun run() {
        independentVoices()
        inheritedAndLocalDuplicates()
        protectedMarkup()
        mixedMarkup()
        rawConflicts()
        partialMarkerDoesNotBlockOtherCues()
        partialCueUsesDeclaredBoundsOnly()
        conflicts()
    }

    private fun independentVoices() {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:ext="urn:test">
              <head><metadata><ttm:agent xml:id="alto" type="person"/></metadata></head>
              <body><div>
                <p begin="1s" ttm:agent="alto" ext:id="first">同<span ttm:role="x-translation">same</span></p>
                <p begin="1s" ttm:agent="bass">同<span ttm:role="x-roman">tong</span></p>
                <p begin="1.2s" ttm:agent="bass"><span begin="1.2s" end="2s">低</span></p>
                <p begin="2.5s"><span begin="2.5s" end="3s">高</span></p>
                <p begin="4s" ttm:agent="bass">待<span ttm:role="x-bg" begin="4s" end="5s">和</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val codec = TtmlCodec()
        val source = codec.parse(raw, LyricsSource.LOCAL).let { it.copy(lines = it.lines.reversed()) }
        val input = GenerationInput(source)
        check(input.targets.map { it.voice } == listOf("bass", "alto", "bass"))
        check(input.targets.map { it.upperBoundMs } == listOf(1200L, 2500L, Long.MAX_VALUE))
        check(input.targets.map { it.endMs } == listOf(1200L, 2500L, 9000L))
        check(input.targets.last().lowerBoundMs == 2000L)
        val result = input.project(listOf(
            listOf(LyricWord(920, 1200, "同")), listOf(LyricWord(900, 2350, "同")), emptyList(),
        ), 5000)
        check(result.lines.take(4) == source.lines.take(4))
        val patched = alignedTtml(source, result)
        check("ext:id=\"first\"" in patched)
        val lines = codec.parse(patched, LyricsSource.LOCAL).lines
        check(lines.single { it.agent == "alto" }.let { it.translation == "same" && it.words.single().endMs == 2350L })
        check(lines.single { it.romanization == "tong" }.let { it.agent == "bass" && it.words.single().endMs == 1200L })
        check(lines.single { it.background }.text == "和" && lines.single { it.text == "待" }.words.isEmpty())
    }

    private fun inheritedAndLocalDuplicates() {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body>
              <div ttm:agent="v1"><p begin="00:01,000">同<span ttm:role="x-translation">A</span></p></div>
              <div ttm:agent="v2"><p begin="1s">同<span ttm:role="x-translation">B</span></p></div>
              <div><p begin="1s" ttm:agent="v1">同<span ttm:role="x-translation">C</span></p></div>
            </body></tt>
        """.trimIndent()
        val codec = TtmlCodec()
        val source = codec.parse(raw, LyricsSource.LOCAL)
        check(source.alignmentRows(TtmlEditCodec.open(source)).map { it?.id } == listOf(0, 1, 2))
        val input = GenerationInput(source)
        check(input.targets.map { it.voice } == listOf("v1", "v2", "v1"))
        val updated = input.project(listOf(emptyList(), listOf(LyricWord(1100, 1400, "同")), emptyList()), 2000)
        val lines = codec.parse(alignedTtml(source, updated), LyricsSource.LOCAL).lines
        check(lines.single { it.words.isNotEmpty() }.translation == "B")
    }

    private fun protectedMarkup() {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body><div ttm:agent="duet">
                <p begin="1s"><span begin="1s" end="2s"><span style="accent">声</span></span></p>
                <p begin="2s">音</p>
              </div></body>
            </tt>
        """.trimIndent()
        val source = TtmlCodec().parse(raw, LyricsSource.LOCAL)
        val input = GenerationInput(source)
        check(input.targets.single().let { it.text == "音" && it.voice == "duet" && it.lowerBoundMs == 2000L })
        val result = input.project(listOf(listOf(LyricWord(2000, 2500, "音"))), 3000)
        check(source.lines.first() == result.lines.first())
        val patched = alignedTtml(source, result)
        check("begin=\"1s\"" in patched && "end=\"2s\"" in patched && "style=\"accent\"" in patched)
    }

    private fun mixedMarkup() {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body><div>
                <p begin="0s" ttm:agent="v2">音</p>
                <p begin="0s">音</p>
                <p begin="1s"><span begin="1s" end="2s"><span style="accent">声</span></span><span begin="2s" end="3s">部</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val source = TtmlCodec().parse(raw, LyricsSource.LOCAL).let { it.copy(lines = it.lines.reversed()) }
        val input = GenerationInput(source)
        check(input.targets.map { it.voice } == listOf("v1", "v2"))
        check(input.targets.first().upperBoundMs == 1000L)
    }

    private fun rawConflicts() {
        for (spans in listOf(
            """<span begin="2s" end="1s">甲</span>""",
            """<span begin="2s">甲</span><span begin="1.3s">乙</span>""",
            """<span end="2s">甲</span><span end="1.3s">乙</span>""",
            """<span begin="2s" end="3s">甲</span><span begin="1s" end="2s">乙</span>""",
        )) {
            val raw = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>
                <p begin="1s">$spans</p><p begin="4s">歌</p>
            </div></body></tt>"""
            val source = TtmlCodec().parse(raw, LyricsSource.LOCAL)
            val failure = runCatching { GenerationInput(source) }.exceptionOrNull()
            check(failure is IllegalArgumentException && "TTML 时间冲突" in failure.message.orEmpty())
            check(source.rawTtml == raw)
        }
    }

    private fun partialMarkerDoesNotBlockOtherCues() {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body><div>
                <p begin="1s" end="3s"><span begin="1.1s">旧</span>词</p>
                <p begin="1.2s" end="2s" ttm:agent="v2">另一声部</p>
                <p begin="3s" end="4s">新词</p>
              </div></body>
            </tt>
        """.trimIndent()
        val codec = TtmlCodec()
        val source = codec.parse(raw, LyricsSource.LOCAL)
        val input = GenerationInput(source)
        check(input.targets.map { it.text } == listOf("另一声部", "新词"))
        check(input.targets.map { it.lowerBoundMs } == listOf(0L, 3_000L))
        val result = input.project(listOf(listOf(LyricWord(1_200L, 1_850L, "另一声部")),
            listOf(LyricWord(3_100L, 3_650L, "新词"))), 4_000)
        val output = alignedTtml(source, result)
        check("begin=\"1.1s\"" in output)
        check(codec.parse(output, LyricsSource.LOCAL).lines.single { it.text == "新词" }.words.isNotEmpty())
    }

    private fun partialCueUsesDeclaredBoundsOnly() {
        val raw = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>
            <p begin="1s"><span begin="1s" end="1.5s">完</span><span begin="2s">段</span></p>
            <p begin="3s">下句</p>
        </div></body></tt>"""
        val codec = TtmlCodec()
        val input = GenerationInput(codec.parse(raw, LyricsSource.LOCAL))
        check(input.targets.single().lowerBoundMs == 3_000L)
        val malformed = raw.replace("<span begin=\"2s\">段</span>",
            "<span begin=\"2s\" end=\"2.3s\"><span begin=\"2.2s\" end=\"3.5s\">段</span></span>")
        val failure = runCatching { GenerationInput(codec.parse(malformed, LyricsSource.LOCAL)) }.exceptionOrNull()
        check(failure is IllegalArgumentException && "时间冲突" in failure.message.orEmpty())
    }

    private fun conflicts() {
        val anchor = LyricLine(1000, 2000, "定", listOf(LyricWord(1000, 2000, "定")))
        val source = LyricsDocument(LyricsSource.LOCAL, LyricsFormat.LRC, listOf(
            anchor, LyricLine(2000, 2500, "唱"), LyricLine(3000, 3900, "歌"),
        ))
        val input = GenerationInput(source)
        fun rejected(first: LyricWord, second: LyricWord) = runCatching {
            input.project(listOf(listOf(first), listOf(second)), 4000)
        }.exceptionOrNull() is IllegalArgumentException
        check(rejected(LyricWord(1950, 2300, "唱"), LyricWord(3000, 3900, "歌")))
        check(rejected(LyricWord(2000, 3100, "唱"), LyricWord(3000, 3900, "歌")))
        check(rejected(LyricWord(2000, 2300, "唱"), LyricWord(3000, 4001, "歌")))
        check(rejected(LyricWord(2300, 2000, "唱"), LyricWord(3000, 3900, "歌")))
        check(runCatching { input.checkAnchors(1999) }.exceptionOrNull() is IllegalArgumentException)
        val overlap = anchor.copy(startMs = 1500, words = listOf(LyricWord(1500, 1800, "定")))
        check(runCatching { GenerationInput(source.copy(lines = source.lines + overlap)) }
            .exceptionOrNull() is IllegalArgumentException)
        check(input.project(listOf(emptyList(), emptyList()), 4000).lines == source.lines)
    }
}
