package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.integration.generationengine.GenerationEngine
import dev.gaboron.spwlyrics.integration.generationengine.GenerationInput
import dev.gaboron.spwlyrics.integration.generationengine.GenerationJob
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.generationengine.GenerationModel
import dev.gaboron.spwlyrics.integration.generationui.GenerationController
import dev.gaboron.spwlyrics.integration.generationui.GenerationPhase
import dev.gaboron.spwlyrics.storage.LyricsUiStateStore
import java.awt.EventQueue
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object GenerationEngineChecks {
    fun run() {
        backgroundDrafts()
        preservedRows()
        noImplicitSetup()
        cancellation()
    }

    private fun backgroundDrafts() {
        val background = dev.gaboron.spwlyrics.integration.generationui.BackgroundTiming()
        val path = java.nio.file.Path.of("song.flac")
        val lyrics = dev.gaboron.spwlyrics.domain.EditableLyrics("<tt/>", emptyList())
        val revision = dev.gaboron.spwlyrics.storage.AudioFileRevision(10, java.nio.file.attribute.FileTime.fromMillis(2), "song")
        val source = dev.gaboron.spwlyrics.integration.generationui.DraftSource(path, revision, lyrics.raw)
        val tags = dev.gaboron.spwlyrics.domain.AudioMetadata(lyrics = lyrics.raw)
        val loaded = dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot(path, revision, tags)
        val state = dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorState(
            loaded = loaded.copy(), draft = tags.copy(), structured = lyrics.copy())
        check(source.matches(state))
        check(!source.matches(state.copy(validating = true)))
        check(!source.matches(state.copy(draft = tags.copy(lyrics = "edited"))))
        check(!source.matches(state.copy(loaded = loaded.copy(revision = revision.copy(size = 11)))))
        background.attach { error("A detached editor must not receive results") }
        background.detach()
        check(!background.deliver(path, lyrics))
        val first = background.drafts.single()
        check(first.audio == path && first.ttml == lyrics.raw)
        background.attach { false }
        check(!background.deliver(path, lyrics))
        background.finish("已生成", null, false)
        background.opened(first)
        check(background.drafts.size == 1 && background.notice != null)
        background.attach { it == lyrics }
        check(background.deliver(path, lyrics))
        background.opened(background.drafts.single())
        check(background.drafts.isEmpty() && background.notice == null)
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
        check(input.targets[1].lowerBoundMs == 0L) // The anonymous anchor is main (v1), not v2.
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
            val track = TrackQuery("song", emptyList(), "", path = file.toString())
            val preferences = temp.resolve("ui.properties")
            GenerationController(temp, LyricsUiStateStore(preferences), { track }, engine,
                { _, _, _ -> error("Unexpected write") }).use { controller ->
                EventQueue.invokeAndWait {
                    controller.configure(controller.options.copy(separate = true, gpu = false, mirrorFirst = false, language = "ja"))
                    check(LyricsUiStateStore(preferences).autoTiming() == controller.options)
                    controller.generate(listOf(track))
                    check(controller.state.phase == GenerationPhase.CONFIRM)
                    check(controller.state.missing.toSet() == GenerationModel.entries.toSet())
                    controller.cancel()
                    check(!controller.state.busy && controller.state.remaining == 0)
                    controller.configure(controller.options.copy(separate = false))
                    controller.alignEditor(track, source) { error("No inference before confirmation") }
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var phase = GenerationPhase.EDITING
                while (phase == GenerationPhase.EDITING && System.nanoTime() < deadline) {
                    EventQueue.invokeAndWait { phase = controller.state.phase }
                    Thread.sleep(10)
                }
                EventQueue.invokeAndWait {
                    check(phase == GenerationPhase.CONFIRM && controller.state.single)
                    check(controller.state.missing == listOf(GenerationModel.HUBERT))
                    controller.background.detach()
                    check(controller.state.phase == GenerationPhase.CONFIRM)
                    controller.cancel()
                }
            }
            check(Files.notExists(temp.resolve("engine")))
            check(Files.notExists(temp.resolve("自动生成歌词")))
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
