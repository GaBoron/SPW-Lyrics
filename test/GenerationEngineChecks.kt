package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.integration.generationengine.GenerationEngine
import dev.gaboron.spwlyrics.integration.generationengine.GenerationInput
import dev.gaboron.spwlyrics.integration.generationengine.GenerationJob
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal object GenerationEngineChecks {
    fun run() {
        preservedRows()
        noImplicitSetup()
        cancellation()
    }

    private fun preservedRows() {
        val source = LyricsDocument(
            LyricsSource.LOCAL, LyricsFormat.TTML, listOf(
                LyricLine(3000, 4000, " 你 ", translation = "you", agent = "v2"),
                LyricLine(1200, 1600, "你", background = true),
                LyricLine(2000, 2500, "唱", words = listOf(LyricWord(2000, 2500, "唱"))),
                LyricLine(1000, 1800, "你", romanization = "ni", agent = "v1"),
                LyricLine(0, 500, "作词：甲", sourceCredit = true),
            ), rawTtml = "<tt/>",
        )
        val input = GenerationInput(source)
        val rows = input.payload().getValue("lines").jsonArray
        check(rows.map { it.jsonObject.getValue("startMs").jsonPrimitive.long } == listOf(1000L, 3000L))
        val aligned = Json.parseToJsonElement("""
            {"lines":[{"cells":[{"text":"你","startMs":980,"endMs":1750}]},
                      {"cells":[{"text":"你","startMs":2900,"endMs":3930}]}]}
        """.trimIndent()).jsonObject
        val bounds = input.constrain(aligned).getValue("lines").jsonArray
        check(bounds[0].jsonObject.getValue("upperBoundMs").jsonPrimitive.long == 2000L)
        check(bounds[1].jsonObject.getValue("lowerBoundMs").jsonPrimitive.long == 2500L)
        val result = input.project(aligned)
        check(result.rawTtml == null)
        check(listOf(1, 2, 4).all { source.lines[it] == result.lines[it] })
        check(result.lines[0] == source.lines[0].copy(
            startMs = 2900, endMs = 3930, words = listOf(LyricWord(2900, 3930, " 你 ")),
        ))
        check(result.lines[3].romanization == "ni" && result.lines[3].startMs == 980L)
        val mismatch = Json.parseToJsonElement(aligned.toString().replace("你", "我")).jsonObject
        check(runCatching { input.project(mismatch) }.isFailure)
    }

    private fun noImplicitSetup() {
        val temp = Files.createTempDirectory("generation-offline")
        try {
            val engine = GenerationEngine(temp.resolve("engine"))
            check(!engine.isReady() && !engine.isReady(true))
            val source = LyricsDocument(LyricsSource.LOCAL, LyricsFormat.LRC, listOf(LyricLine(50, 1000, "你")))
            val file = Files.createFile(temp.resolve("audio.wav"))
            check(runCatching { engine.align(file, source, "auto") {} }.isFailure)
            check(Files.notExists(temp.resolve("engine")))
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    private fun cancellation() {
        val job = GenerationJob()
        val called = CountDownLatch(1)
        job.withCancellation(called::countDown) {
            job.cancel()
            check(called.await(3, TimeUnit.SECONDS))
        }
        check(runCatching { job.checkActive() }.exceptionOrNull() is CancellationException)
    }
}
