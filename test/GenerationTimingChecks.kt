package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.VocalEnvelope
import dev.gaboron.spwlyrics.application.generation.processAlignment
import dev.gaboron.spwlyrics.application.generation.smoothSyllables
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.codec.TtmlXmlDocument
import dev.gaboron.spwlyrics.codec.alignedTtml
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal object GenerationTimingChecks {
    fun run() {
        sustainAndConfidence()
        neighbouringVocals()
        smoothAndSnap()
        ttmlProjection()
    }

    private fun envelope(vararg audible: IntRange, noise: Float = 0.002f): String {
        val bytes = ByteBuffer.allocate(600 * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        repeat(600) { i -> bytes.putFloat(if (audible.any { i in it }) 0.25f else noise) }
        return Base64.getEncoder().encodeToString(bytes.array())
    }

    private fun sustainAndConfidence() {
        val input = Json.parseToJsonElement("""
            {"rms":"${envelope(25..129, 153..229)}","onsetRms":"","audioDurationMs":12000,
             "headers":{"ti":"Demo"},"engineInfo":"CTC","lines":[
             {"isMetadataLine":true,"startMs":0,"endMs":400,"cells":[{"text":"作词：甲"}]},
             {"isMetadataLine":false,"startMs":500,"endMs":4500,"confidence":90,"translations":["Hi"],
              "pauseAfter":[false,false,false,true,false,false],"cells":[
                {"text":"好","startMs":500,"endMs":540},{"text":"久","startMs":660,"endMs":740},
                {"text":"不","startMs":900,"endMs":2100},{"text":"见 ","startMs":2200,"endMs":2400},
                {"text":"飞","startMs":3050,"endMs":3110},{"text":"近","startMs":3250,"endMs":4100}]},
             {"startMs":4700,"endMs":5500,"confidence":80,"pauseAfter":[],"cells":[
                {"text":"你","startMs":4700,"endMs":5300},{"text":"好","startMs":5200,"endMs":5100}]}]}
        """).jsonObject
        val result = processAlignment(input)
        val rows = result.getValue("lines").jsonArray
        check(rows.first() == input.getValue("lines").jsonArray.first())
        check(result["headers"] == input["headers"] && result["rms"] == null)
        val line = rows[1].jsonObject
        check(line.getValue("translations").jsonArray.single().jsonPrimitive.content == "Hi")
        check(line.getValue("confidence").jsonPrimitive.double == 92.8)
        val words = line.getValue("cells").jsonArray.map {
            val cell = it.jsonObject
            cell.getValue("startMs").jsonPrimitive.long..cell.getValue("endMs").jsonPrimitive.long
        }
        check(words[0].first == 500L && words.last().last == 4600L)
        check(words[3].last == 2600L && words[4].first == 3050L)
        check(words.all { it.last - it.first >= 100 })
        check(words.zipWithNext().filterIndexed { i, _ -> i != 3 }.all { (a, b) -> a.last == b.first })
        val repaired = rows[2].jsonObject.getValue("cells").jsonArray
        val previous = repaired[0].jsonObject.getValue("endMs").jsonPrimitive.long
        val next = repaired[1].jsonObject
        check(previous <= next.getValue("startMs").jsonPrimitive.long && previous < next.getValue("endMs").jsonPrimitive.long)
    }

    private fun neighbouringVocals() {
        val input = Json.parseToJsonElement("""
            {"rms":"${envelope(10..279)}","onsetRms":"${envelope(10..500)}","audioDurationMs":12000,
             "lines":[{"startMs":0,"endMs":5500,"confidence":88,"pauseAfter":[],
                       "lowerBoundMs":1200,"upperBoundMs":3300,
                       "cells":[{"text":"你","startMs":900,"endMs":1600},{"text":"好","startMs":2100,"endMs":3600}]}]}
        """).jsonObject
        val row = processAlignment(input).getValue("lines").jsonArray.single().jsonObject
        check(row.getValue("startMs").jsonPrimitive.long == 1200L)
        check(row.getValue("endMs").jsonPrimitive.long == 3300L)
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
