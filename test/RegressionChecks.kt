package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.application.BackgroundAttemptGate
import dev.gaboron.spwlyrics.application.LyricsLoadPhase
import dev.gaboron.spwlyrics.integration.preservePausedLyricsClock
import dev.gaboron.spwlyrics.application.PreferredSourceMatchPolicy
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.recordingIds
import dev.gaboron.spwlyrics.provider.AmllRecord
import dev.gaboron.spwlyrics.provider.AmllSearchIndex
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object RegressionChecks {
    @JvmStatic fun main(args: Array<String>) {
        PluginLogChecks.run()
        TelemetryChecks.run()
        LocalApiChecks.run()
        externalRecording()
        LyricsRankingChecks.run()
        ExtendedProvidersChecks.run()
        replacementPolicy()
        backgroundRetry()
        concurrentCallbacks()
        reloadClock()
        ManualLyricsChecks.run()
        MusicBrainzChecks.run()
        SodaMusicChecks.run()
        LyricsCreditChecks.run()
        LyricsDiffChecks.run()
        TimingTextChecks.run()
        AnalysisProcessChecks.run()
        BatchMetadataChecks.run()
        BatchTrackFilterChecks.run()
        GenerationPlaybackChecks.run()
        LyricsCacheChecks.run()
        GenerationTimingChecks.run()
        GenerationChecks.run()
        GenerationEngineChecks.run()
        GenerationAudioChecks.run()
        SingingAlignmentChecks.run()
        MmsAlignmentChecks.run()
        GenerationInputChecks.run()
        GenerationSignalChecks.run()
        DurationDecoderChecks.run()
        GenerationStructureChecks.run()
        GenerationPathChecks.run()
        JointAlignmentChecks.run()
        GenerationUncertaintyChecks.run()
        AlignmentMetricsChecks.run()
        println("Replacement policy, background retry, lyric clock, manual selection, Soda Music, lyric credits, timing text, audio cancellation and batch metadata checks passed")
    }

    private fun externalRecording() {
        val id = "0123456789ABCDEFGHIJKL"
        check(recordingIds(null).isEmpty())
        check(recordingIds(arrayOf<Any>("serviceId=", "bad name=x", 123)).isEmpty())
        check(recordingIds(arrayOf("serviceId=x", "SERVICEID=y")).isEmpty())
        val query = TrackQuery("Track", listOf("Singer", "Band"), "", durationMs = 190000,
            externalIds = recordingIds(arrayOf("serviceId=$id")))
        val index = AmllSearchIndex(listOf(AmllRecord("entry", listOf("Track"), listOf("歌手", "乐队"),
            emptyList(), mapOf("serviceId" to listOf("other", id)), null)))
        check(index.search(query, "unrelated", 5, manual = true).isEmpty())
        val match = index.search(query, "unrelated", 5, manual = false).single()
        fun accepts(candidate: dev.gaboron.spwlyrics.domain.LyricsCandidate) =
            MatchEngine.decide(query, listOf(candidate), PreferredSourceMatchPolicy::accepts).winner != null
        check(accepts(match))
        check(!accepts(match.copy(externalIds = mapOf("serviceId" to id.lowercase()))))
        check(!accepts(match.copy(title = "Track (Live)")))
        check(!accepts(match.copy(durationMs = 210000)))
    }

    private fun replacementPolicy() {
        val before = LyricsLoadPhase.BEFORE_LOCAL
        val missing = LyricsLoadPhase.AFTER_LOCAL_MISSING
        check(AutomaticReplacementPolicy.ALWAYS.allowsAutomaticLoad(before))
        check(!AutomaticReplacementPolicy.ALWAYS.allowsAutomaticLoad(missing))
        check(!AutomaticReplacementPolicy.WHEN_LOCAL_MISSING.allowsAutomaticLoad(before))
        check(AutomaticReplacementPolicy.WHEN_LOCAL_MISSING.allowsAutomaticLoad(missing))
        check(LyricsLoadPhase.entries.none { AutomaticReplacementPolicy.MANUAL_ONLY.allowsAutomaticLoad(it) })
        for (policy in AutomaticReplacementPolicy.entries) {
            check(AutomaticReplacementPolicy.fromConfigValue(policy.configValue) == policy)
        }
        check(AutomaticReplacementPolicy.fromConfigValue("unknown") == AutomaticReplacementPolicy.ALWAYS)
    }

    private fun backgroundRetry() {
        var now = 0L
        val gate = BackgroundAttemptGate(2) { now }
        check(gate.allow("A", false))
        now = 1_999_999_999L
        check(!gate.allow("A", false))
        check(gate.allow("B", false))
        now = 2_000_000_000L
        check(gate.allow("A", false)) { "Retry must open at the interval boundary" }
        now += 1
        check(gate.allow("A", true))
        check(!gate.allow("A", false)) { "Forced attempts must also reset the cooldown" }
        gate.clear("A")
        check(gate.allow("A", false))
        check(!gate.allow("B", false)) { "Clearing one track must not clear another" }
    }

    private fun concurrentCallbacks() {
        val gate = BackgroundAttemptGate(60) { 0L }
        val workers = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val results = (0 until 32).map {
                workers.submit<Boolean> {
                    check(start.await(5, TimeUnit.SECONDS))
                    gate.allow("same-track", false)
                }
            }
            start.countDown()
            check(results.count { it.get(5, TimeUnit.SECONDS) } == 1) {
                "Concurrent callbacks started duplicate background work"
            }
        } finally {
            workers.shutdownNow()
        }
    }

    private fun reloadClock() {
        fun clockActions(initiallyPlaying: Boolean, resumeDuringPause: Boolean = false): List<String> {
            var playing = initiallyPlaying
            return buildList {
                preservePausedLyricsClock(
                    isPlaying = { playing },
                    pause = {
                        add("pause")
                        playing = resumeDuringPause
                    },
                    resume = { add("resume") },
                )
            }
        }

        check(clockActions(initiallyPlaying = true).isEmpty())
        check(clockActions(initiallyPlaying = false) == listOf("pause"))
        check(clockActions(initiallyPlaying = false, resumeDuringPause = true) == listOf("pause", "resume"))
    }
}
