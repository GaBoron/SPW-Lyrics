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
        check(input.targets.map { it.startMs } == listOf(1000L, 3000L))
        val aligned = listOf(listOf(LyricWord(980, 1750, "你")), listOf(LyricWord(2900, 3930, "你")))
        check(input.targets[0].upperBoundMs == 2000L)
        check(input.targets[1].lowerBoundMs == 2500L)
        val result = input.project(aligned)
        check(result.rawTtml == null)
        check(listOf(1, 2, 4).all { source.lines[it] == result.lines[it] })
        check(result.lines[0] == source.lines[0].copy(
            startMs = 2900, endMs = 3930, words = listOf(LyricWord(2900, 3930, " 你 ")),
        ))
        check(result.lines[3].romanization == "ni" && result.lines[3].startMs == 980L)
        val mismatch = aligned.map { row -> row.map { it.copy(text = "我") } }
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
