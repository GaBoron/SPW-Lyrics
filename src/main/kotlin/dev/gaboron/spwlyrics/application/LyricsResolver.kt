package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.domain.LyricsQualityProfile
import dev.gaboron.spwlyrics.domain.LyricsQualityRanking
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.provider.LyricsProvider
import dev.gaboron.spwlyrics.provider.IndexedLyricsProvider
import dev.gaboron.spwlyrics.storage.CachedLyrics
import java.time.Clock
import java.util.concurrent.TimeUnit

data class ResolvedLyrics(
    val candidate: LyricsCandidate,
    val document: LyricsDocument,
    val selectionKey: String = "",
    val matchScore: Double = 0.0,
    val sameRecording: Boolean = false,
)

internal data class FetchedLyrics(
    val candidate: LyricsCandidate,
    val document: LyricsDocument,
    val matchScore: Double = 0.0,
    val sameRecording: Boolean = false,
    val profile: LyricsQualityProfile = LyricsQualityRanking.profile(document),
)

class LyricsResolver(
    providers: List<LyricsProvider>,
    private val clock: Clock = Clock.systemUTC(),
    private val preferences: () -> LyricsPreferences = { LyricsPreferences() },
) : AutoCloseable {
    private val providers = providers.associateBy(LyricsProvider::source)
    private val searchSequence = java.util.concurrent.atomic.AtomicLong()
    private val manualCandidateInspector = ManualCandidateInspector()
    private val providerTasks = ProviderTaskPool(parallelism = FOREGROUND_PARALLELISM)
    private val precacheTasks = ProviderTaskPool(parallelism = PRECACHE_PARALLELISM)
    private val manualTasks = ProviderTaskPool(parallelism = MANUAL_PARALLELISM)

    fun resolveAutomaticProgressively(
        query: TrackQuery,
        snapshotDeadlineNanos: Long,
        background: Boolean = false,
        onSnapshot: (ResolvedLyrics) -> Unit,
    ): ResolvedLyrics? = resolveAutomatic(
        query = query,
        snapshotDeadlineNanos = snapshotDeadlineNanos,
        onSnapshot = onSnapshot,
        taskPool = if (background) precacheTasks else providerTasks,
    )

    fun resolveAutomaticFully(
        query: TrackQuery,
        onProgress: (LyricsResolutionProgress) -> Unit = {},
    ): ResolvedLyrics? = resolveAutomatic(
        query = query,
        snapshotDeadlineNanos = System.nanoTime(),
        onSnapshot = {},
        onProgress = onProgress,
    )

    fun hasIndexedSources(): Boolean = preferences().sources.any { providers[it] is IndexedLyricsProvider }

    fun resolveIndexUpgrade(query: TrackQuery): ResolvedLyrics? =
        resolveAutomatic(query, System.nanoTime(), {}, onlyUnchecked = true)

    private fun resolveAutomatic(
        query: TrackQuery,
        snapshotDeadlineNanos: Long,
        onSnapshot: (ResolvedLyrics) -> Unit,
        onProgress: (LyricsResolutionProgress) -> Unit = {},
        taskPool: ProviderTaskPool = providerTasks,
        onlyUnchecked: Boolean = false,
    ): ResolvedLyrics? {
        val searchId = searchSequence.incrementAndGet()
        val started = System.nanoTime()
        val order = preferences()
        // order.sources is sorted by searchPriority (low-latency, high-hit-rate first), so the
        // bounded pool starts fast primary sources first and leaves slower ones queued for cancellation.
        val selected = order.sources.filter { it.hasLyrics }.mapNotNull(providers::get)
            .filter { !onlyUnchecked || it is IndexedLyricsProvider }
        val fullTimeoutMillis = maxOf(
            FULL_SEARCH_TIMEOUT_MILLIS,
            (selected.maxOfOrNull { it.automaticSearchBudgetMillis } ?: 0) + PROVIDER_FINISH_ALLOWANCE_MILLIS,
        )
        onProgress(LyricsResolutionProgress(LyricsResolutionStage.SEARCHING, 0.04, "开始搜索 ${selected.size} 个已启用来源"))
        PluginLog.detail { "自动匹配 #$searchId 词源=${selected.size} 预缓存=${taskPool === precacheTasks}" }
        var published: FetchedLyrics? = null
        val completed = taskPool.collectProgressively<FetchedLyrics>(
            tasks = selected.map { provider ->
                { emit ->
                    resolveProvider(
                        provider, query,
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(provider.automaticSearchBudgetMillis),
                        searchId, onlyUnchecked, emit,
                    )
                }
            },
            snapshotDeadlineNanos = snapshotDeadlineNanos,
            completionDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(fullTimeoutMillis),
            stopWhen = { results, pending -> shouldStopEarly(results, pending, selected) },
            onProgress = { results, pending ->
                val finished = selected.size - pending.size
                val pendingNames = pending.joinToString("、") { selected[it].source.displayName }
                val waiting = pendingNames.takeIf(String::isNotBlank)?.let { "；等待：$it" }.orEmpty()
                val best = LyricsSelectionPolicy.select(results.map(IndexedValue<FetchedLyrics>::value))
                val detail = best?.let {
                    "已检查 $finished/${selected.size} 个来源，当前最佳：${it.candidate.source.displayName}$waiting"
                } ?: "已检查 $finished/${selected.size} 个来源$waiting"
                onProgress(
                    LyricsResolutionProgress(
                        LyricsResolutionStage.SEARCHING,
                        0.04 + 0.66 * finished / selected.size.coerceAtLeast(1),
                        detail,
                    ),
                )
            },
        ) { snapshot ->
            val best = LyricsSelectionPolicy.select(snapshot.map { it.value })
            val previous = published
            if (best != null && (previous == null || LyricsSelectionPolicy.canReplace(previous.profile, best.profile))) {
                published = best
                resolved(best)?.copy(selectionKey = order.key)?.let(onSnapshot)
            }
        }
        val resolved = selectResolved(completed, order)
        PluginLog.detail { "自动匹配 #$searchId 选定=${resolved?.document?.source ?: "无"}" }
        PluginLog.debug { "自动匹配 #$searchId 耗时=${(System.nanoTime() - started) / 1_000_000}ms" }
        onProgress(
            LyricsResolutionProgress(
                LyricsResolutionStage.SELECTING,
                0.76,
                resolved?.let { "已选定 ${it.document.source.displayName}，正在检查翻译" } ?: "没有找到可靠歌词",
            ),
        )
        return resolved
    }

    fun searchManual(
        query: TrackQuery,
        keywords: String,
        source: LyricsSource?,
        onStatus: (ProviderSearchStatus) -> Unit = {},
    ): List<CandidateScore> {
        val selected = if (source == null) {
            preferences().sources.mapNotNull(providers::get)
        } else {
            listOfNotNull(providers[source])
        }
        PluginLog.info("手动搜索 词源=${source?.name ?: "全部"}")
        return ManualLyricsSearch(manualTasks, manualCandidateInspector)
            .search(selected, query, keywords) { status ->
                val event = "手动搜索 ${status.source} ${status.phase}"
                when (status.phase) {
                    ProviderSearchPhase.FAILED, ProviderSearchPhase.TIMED_OUT -> PluginLog.warning(event)
                    else -> PluginLog.detail { event }
                }
                onStatus(status)
            }.also { PluginLog.detail { "手动搜索 候选=${it.size}" } }
    }

    fun fetchManual(candidate: LyricsCandidate): ResolvedLyrics? = providers[candidate.source]?.let { provider ->
        val document = manualCandidateInspector.fetch(provider, candidate) ?: run {
            PluginLog.warning("读取所选歌词失败 ${candidate.source}")
            return@let null
        }
        resolved(FetchedLyrics(candidate, document))
    }

    /** Reuses the exact automatic document for manual preview and apply, including disk cache hits. */
    fun rememberManual(resolved: ResolvedLyrics) {
        manualCandidateInspector.cache(resolved.candidate, resolved.document)
    }

    fun inspectManual(candidates: List<LyricsCandidate>, report: (LyricsCandidate) -> Unit) {
        manualCandidateInspector.inspect(
            candidates.filter { it.source.hasLyrics }.mapNotNull { candidate ->
                providers[candidate.source]?.let { ManualCandidateRequest(it, candidate) }
            },
            report,
        )
    }

    fun toCache(resolved: ResolvedLyrics): CachedLyrics = CachedLyrics(
        document = resolved.document,
        encoded = SpwLyricsEncoder.preencode(resolved.document),
        savedAtEpochMs = clock.millis(),
        selectionKey = resolved.selectionKey,
        candidate = resolved.candidate.copy(qualityHint = resolved.document.quality),
    )

    private fun search(provider: LyricsProvider, query: TrackQuery, keywords: String): List<LyricsCandidate> =
        runCatching { provider.search(query, keywords) }
            .onFailure { error ->
                PluginLog.taskFailure("自动搜索失败 ${provider.source}", error)
            }.getOrDefault(emptyList())

    private fun resolved(fetched: FetchedLyrics): ResolvedLyrics? =
        fetched.document.takeIf { it.lines.any { line -> line.text.isNotBlank() } }
            ?.let {
                ResolvedLyrics(
                    candidate = fetched.candidate,
                    document = it,
                    matchScore = fetched.matchScore,
                    sameRecording = fetched.sameRecording,
                )
            }

    fun selectionPreferences(): LyricsPreferences = preferences()
    fun metadata(candidate: LyricsCandidate): LyricsCandidate = providers[candidate.source]?.metadata(candidate) ?: candidate
    fun selectionKey(): String = preferences().key

    fun canReplace(query: TrackQuery, current: ResolvedLyrics, replacement: ResolvedLyrics): Boolean =
        canReplace(current.document, replacement.document, query.durationMs)

    fun canReplace(current: LyricsDocument, replacement: LyricsDocument, trackDurationMs: Long? = null): Boolean =
        LyricsSelectionPolicy.canReplace(
            LyricsQualityRanking.profile(current, trackDurationMs),
            LyricsQualityRanking.profile(replacement, trackDurationMs),
        )

    fun shouldUpgrade(document: LyricsDocument, trackDurationMs: Long? = null): Boolean =
        LyricsSelectionPolicy.shouldUpgrade(
            profile = LyricsQualityRanking.profile(document, trackDurationMs),
            enabledSources = preferences().enabledSources,
        )

    private fun selectResolved(completed: List<IndexedValue<FetchedLyrics>>, order: LyricsPreferences): ResolvedLyrics? =
        LyricsSelectionPolicy.select(completed.map(IndexedValue<FetchedLyrics>::value))
            ?.let(::resolved)
            ?.copy(selectionKey = order.key)

    private fun shouldStopEarly(
        completed: List<IndexedValue<FetchedLyrics>>,
        pending: Set<Int>,
        selected: List<LyricsProvider>,
    ): Boolean {
        val best = LyricsSelectionPolicy.select(completed.map { it.value }) ?: return false
        if (pending.any { selected[it].source == best.candidate.source }) return false
        return LyricsSelectionPolicy.canStopEarly(best, pending.map { selected[it].source })
    }

    private fun resolveProvider(
        provider: LyricsProvider,
        query: TrackQuery,
        deadlineNanos: Long,
        searchId: Long,
        onlyUnchecked: Boolean,
        emit: (FetchedLyrics) -> Unit,
    ) {
        val batches = if (provider is IndexedLyricsProvider) {
            provider.automaticBatches(query, deadlineNanos, onlyUnchecked)
        } else {
            provider.automaticSearchQueries(query).asSequence()
                .takeWhile { System.nanoTime() < deadlineNanos && !Thread.currentThread().isInterrupted }
                .map { search(provider, query, it) }
        }
        val candidates = linkedMapOf<String, LyricsCandidate>()
        for (batch in batches) {
            if (System.nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted) return
            // Refreshed indexes replace stale metadata. Keyword fallbacks accumulate evidence.
            if (provider is IndexedLyricsProvider) candidates.clear()
            batch.forEach { candidates.putIfAbsent(it.remoteId, it) }
            val decision = MatchEngine.decide(query, candidates.values.toList())
            val shortlist = MatchEngine.alternatives(decision)
            PluginLog.debug {
                "自动匹配 #$searchId ${provider.source} 候选=${candidates.size} " +
                    "可靠候选=${shortlist.size} 歧义=${decision.ambiguous}"
            }
            for (score in shortlist.take(MAX_FETCHES_PER_BATCH)) {
                if (System.nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted) return
                val document = fetchDocument(provider, score.candidate) ?: continue
                emit(FetchedLyrics(
                    candidate = score.candidate,
                    document = document,
                    matchScore = score.score,
                    sameRecording = score.sameRecording,
                    profile = LyricsQualityRanking.profile(document, query.durationMs),
                ))
            }
            if (provider !is IndexedLyricsProvider && shortlist.isNotEmpty()) return
        }
    }

    override fun close() {
        providerTasks.close()
        precacheTasks.close()
        manualTasks.close()
        providers.values.filterIsInstance<AutoCloseable>().forEach { provider -> runCatching { provider.close() } }
    }

    private fun fetchDocument(provider: LyricsProvider, candidate: LyricsCandidate): LyricsDocument? =
        runCatching { provider.fetch(candidate) }.onFailure {
            PluginLog.taskFailure("自动获取歌词失败 ${provider.source}", it)
        }.getOrNull()?.takeIf { it.lines.isNotEmpty() }

    private companion object {
        const val MAX_FETCHES_PER_BATCH = 3
        const val FOREGROUND_PARALLELISM = 4
        const val PRECACHE_PARALLELISM = 2
        const val MANUAL_PARALLELISM = 6
        const val PROVIDER_FINISH_ALLOWANCE_MILLIS = 8_000L
        const val FULL_SEARCH_TIMEOUT_MILLIS = 20_000L
    }
}
