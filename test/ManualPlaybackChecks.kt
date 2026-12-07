package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchController
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchOperations
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchState
import java.awt.EventQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object ManualPlaybackChecks {
    private val first = TrackQuery("First", listOf("Artist"), "Album", path = "/test/first.flac")
    private val second = first.copy(title = "Second", path = "/test/second.flac")
    private val draft = first.copy(title = "Draft", path = "/test/draft.flac")

    fun run() {
        defaultApplyFollowsConfiguration()
        val operations = PlaybackOperations(first)
        val controller = ManualSearchController(operations)
        try {
            edt { controller.followCurrentTrack() }
            await { controller.state.query == first && controller.state.searched }

            edt {
                controller.keywords("custom search")
                controller.followCurrentTrack()
            }
            await { !controller.state.readingTrack }
            edt { check(controller.state.keywords == "custom search") }

            edt { controller.searchMetadata(draft) }
            await { controller.state.metadataOnly && controller.state.searched }
            operations.playing = second
            edt { controller.followCurrentTrack() }
            await { controller.state.query == second && controller.state.searched && !controller.state.metadataOnly }

            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            operations.read = {
                started.countDown()
                try {
                    release.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // Simulate a host read returning an old snapshot even after cancellation.
                }
                first
            }
            try {
                edt { controller.followCurrentTrack() }
                check(started.await(5, TimeUnit.SECONDS))
                operations.read = null
                edt { controller.followCurrentTrack() }
                await { controller.state.query == second && !controller.state.readingTrack }
            } finally {
                release.countDown()
            }

            operations.playing = null
            edt { controller.followCurrentTrack() }
            await { controller.state.query == null && !controller.state.readingTrack }
        } finally {
            edt { controller.close() }
        }
    }

    private fun defaultApplyFollowsConfiguration() {
        val candidate = LyricsCandidate(LyricsSource.QQ, "1", first.title, first.artists)
        val row = MatchEngine.score(first, candidate)
        val document = LyricsDocument(candidate.source, LyricsFormat.PLAIN,
            listOf(LyricLine(text = "Lyrics", translation = "Translation", romanization = "Romanized")))
        val operations = PlaybackOperations(first)
        val controller = ManualSearchController(operations, ManualSearchState(
            query = first, selected = row, document = document, readingTrack = false,
        ))
        try {
            edt { controller.apply() }
            await { controller.state.selectedIsApplied && !controller.state.mutating }
            check(operations.lastApplied == LyricsPlaybackContent(romanizationFirst = true))

            edt {
                operations.mode = LyricsContentMode.TRANSLATION_ROMANIZATION
                controller.reloadDefaultContent()
                controller.apply()
            }
            await { !controller.state.mutating }
            check(operations.lastApplied == LyricsPlaybackContent())

            edt {
                operations.mode = LyricsContentMode.ROMANIZATION
                controller.reloadDefaultContent()
                controller.apply()
            }
            await { !controller.state.mutating }
            check(operations.lastApplied?.parts == setOf(LyricsPart.ORIGINAL, LyricsPart.ROMANIZATION))

            edt { controller.apply(setOf(LyricsPart.TRANSLATION)) }
            await { !controller.state.mutating }
            check(operations.lastApplied?.parts == setOf(LyricsPart.TRANSLATION))
        } finally {
            edt { controller.close() }
        }
    }

    private fun edt(action: () -> Unit) = EventQueue.invokeAndWait(action)

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            var ready = false
            edt { ready = condition() }
            if (ready) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        error("Manual search did not settle on the expected playback state")
    }

    private class PlaybackOperations(@Volatile var playing: TrackQuery?) : ManualSearchOperations {
        @Volatile var read: (() -> TrackQuery?)? = null
        var mode = LyricsContentMode.DEFAULT
        @Volatile var lastApplied: LyricsPlaybackContent? = null
        override fun defaultContentMode() = mode
        override fun currentQuery() = read?.invoke() ?: playing
        override fun applied(query: TrackQuery) = null
        override fun search(query: TrackQuery, keywords: String, source: LyricsSource?,
            onStatus: (ProviderSearchStatus) -> Unit): List<CandidateScore> = emptyList()
        override fun preview(candidate: LyricsCandidate) = null
        override fun automatic(query: TrackQuery) = null
        override fun inspect(candidates: List<LyricsCandidate>, report: (LyricsCandidate) -> Unit) = Unit
        override fun apply(query: TrackQuery, candidate: LyricsCandidate, content: LyricsPlaybackContent): Boolean {
            lastApplied = content
            return true
        }
        override fun useLocal(query: TrackQuery) = false
        override fun useAutomatic(query: TrackQuery) = false
        override fun delay(query: TrackQuery) = 0
        override fun setDelay(query: TrackQuery, delayMs: Int) = false
        override fun metadata(candidate: LyricsCandidate) = candidate
        override fun editMetadata(query: TrackQuery, candidate: LyricsCandidate,
            document: dev.gaboron.spwlyrics.domain.LyricsDocument?, preserveDraft: Boolean) = Unit
    }
}
