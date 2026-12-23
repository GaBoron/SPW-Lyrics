package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsQualityRanking
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.provider.LyricsProvider
import dev.gaboron.spwlyrics.provider.ProviderSearchFailure
import dev.gaboron.spwlyrics.telemetry.SourceOutcome
import dev.gaboron.spwlyrics.telemetry.Telemetry
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Keeps each provider's outcome through parallel search without delaying results for status probes. */
internal class ManualLyricsSearch(
    private val tasks: ProviderTaskPool,
    private val inspector: ManualCandidateInspector,
    private val timeoutMillis: Long = 6_000,
) {
    fun search(
        providers: List<LyricsProvider>,
        query: TrackQuery,
        keywords: String,
        onStatus: (ProviderSearchStatus) -> Unit,
    ): List<CandidateScore> {
        val ready = providers.filter { provider ->
            val configuration = provider.configurationStatus()
            if (configuration != null) onStatus(configuration)
            configuration == null
        }
        val accepting = ready.map { AtomicBoolean(true) }
        val latest = ready.map { AtomicReference(ProviderSearchStatus(it.source, ProviderSearchPhase.SEARCHING, "正在搜索…")) }
        latest.forEach { onStatus(it.get()) }
        val results = tasks.collect(
            ready.mapIndexed { index, provider ->
                {
                    val report: (ProviderSearchStatus) -> Unit = { status ->
                        synchronized(accepting[index]) {
                            if (accepting[index].get() && !Thread.currentThread().isInterrupted) {
                                latest[index].set(status)
                                onStatus(status)
                            }
                        }
                    }
                    val started = System.nanoTime()
                    runCatching { provider.searchManual(query, keywords, 8, report) }
                        .onSuccess { list ->
                            val elapsed = (System.nanoTime() - started) / 1_000_000L
                            Telemetry.sourceCall(provider.source, if (list.isEmpty()) SourceOutcome.EMPTY else SourceOutcome.OK, elapsed)
                        }
                        .getOrElse { error ->
                            val elapsed = (System.nanoTime() - started) / 1_000_000L
                            if (error !is InterruptedException && !Thread.currentThread().isInterrupted) {
                                Telemetry.sourceCall(provider.source, SourceOutcome.ERROR, elapsed, error)
                                PluginLog.taskFailure("手动搜索异常 ${provider.source}", error)
                                report(ProviderSearchFailure.status(provider.source, error))
                            }
                            emptyList()
                        }
                }
            },
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis),
        )
        val finished = results.map { it.index }.toSet()
        ready.forEachIndexed { index, provider ->
            if (index !in finished) synchronized(accepting[index]) {
                accepting[index].set(false)
                if (latest[index].get().phase !in setOf(ProviderSearchPhase.NOT_CONFIGURED, ProviderSearchPhase.FAILED, ProviderSearchPhase.TIMED_OUT)) {
                    Telemetry.sourceCall(provider.source, SourceOutcome.ERROR, timeoutMillis, TimeoutException("manual search timeout"))
                    onStatus(ProviderSearchStatus(provider.source, ProviderSearchPhase.TIMED_OUT, "搜索期限内未完成，请稍后重试。"))
                }
            }
        }
        val profiles = mutableMapOf<Pair<dev.gaboron.spwlyrics.domain.LyricsSource, String>, dev.gaboron.spwlyrics.domain.LyricsQualityProfile>()
        val candidates = results.flatMap { it.value }.map { candidate ->
            val cached = inspector.cached(candidate)
            if (cached != null) {
                profiles[candidate.source to candidate.remoteId] = LyricsQualityRanking.profile(cached, query.durationMs)
            }
            candidate.copy(qualityHint = cached?.quality)
        }
        return candidates.map { MatchEngine.score(query, it) }.sortedWith(
            Comparator<CandidateScore> { left, right ->
                compareValues(right.passesAutomaticGate, left.passesAutomaticGate).takeIf { it != 0 }?.let { return@Comparator it }
                compareValues(right.sameRecording, left.sameRecording).takeIf { it != 0 }?.let { return@Comparator it }
                val leftProfile = profiles[left.candidate.source to left.candidate.remoteId]
                val rightProfile = profiles[right.candidate.source to right.candidate.remoteId]
                if (leftProfile != null && rightProfile != null) {
                    LyricsQualityRanking.compareQuality(leftProfile, rightProfile).takeIf { it != 0 }?.let { return@Comparator it }
                }
                compareValues(right.score, left.score).takeIf { it != 0 }?.let { return@Comparator it }
                compareValues(left.candidate.source.priority, right.candidate.source.priority)
            },
        )
    }
}
