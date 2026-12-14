package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.codec.TtmlCodec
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
        protectedMarkup()
        mixedMarkup()
        rawConflicts()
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
