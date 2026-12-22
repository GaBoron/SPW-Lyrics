package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.provider.LyricsProvider
import dev.gaboron.spwlyrics.storage.CachedLyrics
import dev.gaboron.spwlyrics.telemetry.SourceOutcome
import dev.gaboron.spwlyrics.telemetry.Telemetry
import java.time.Clock
import java.util.concurrent.TimeUnit

data class ResolvedLyrics(
    val candidate: LyricsCandidate,
    val document: LyricsDocument,
    val selectionKey: String = "",
)

internal data class FetchedLyrics(
    val candidate: LyricsCandidate,
    val document: LyricsDocument,
)

class LyricsResolver(
    providers: List<LyricsProvider>,
    private val clock: Clock = Clock.systemUTC(),
    private val preferences: () -> LyricsPreferences = { LyricsPreferences() },
) : AutoCloseable {
    private val providers = providers.associateBy(LyricsProvider::source)
    private val searchSequence = java.util.concurrent.atomic.AtomicLong()
    private val manualCandidateInspector = ManualCandidateInspector()
    private val providerTasks = ProviderTaskPool()
    private val precacheTasks = ProviderTaskPool(parallelism = 7)

    fun resolveAutomaticProgressively(
        query: TrackQuery,
        snapshotDeadlineNanos: Long,
        background: Boolean = false,
        onSnapshot: (ResolvedLyrics) -> Unit,
    ): ResolvedLyrics? = resolveAutomatic(query, snapshotDeadlineNanos, LyricsQuality.PLAIN, onSnapshot,
        taskPool = if (background) precacheTasks else providerTasks)

    fun resolveAutomaticFully(
        query: TrackQuery,
        onProgress: (LyricsResolutionProgress) -> Unit = {},
    ): ResolvedLyrics? {
        val now = System.nanoTime()
        return resolveAutomatic(
            query = query,
            snapshotDeadlineNanos = now,
            minimumQuality = LyricsQuality.PLAIN,
            onSnapshot = {},
            onProgress = onProgress,
        )
    }

    private fun resolveAutomatic(
        query: TrackQuery,
        snapshotDeadlineNanos: Long,
        minimumQuality: LyricsQuality,
        onSnapshot: (ResolvedLyrics) -> Unit,
        onProgress: (LyricsResolutionProgress) -> Unit = {},
        completionDeadlineNanos: Long = Long.MAX_VALUE,
        taskPool: ProviderTaskPool = providerTasks,
    ): ResolvedLyrics? {
        val searchId = searchSequence.incrementAndGet()
        val started = System.nanoTime()
        val order = preferences()
        val selected = order.sources.filter { it != LyricsSource.LOCAL && it.hasLyrics }.mapNotNull(providers::get)
        val fullTimeoutMillis = maxOf(FULL_SEARCH_TIMEOUT_MILLIS,
            (selected.maxOfOrNull { it.automaticSearchBudgetMillis } ?: 0) + PROVIDER_FINISH_ALLOWANCE_MILLIS)
        onProgress(LyricsResolutionProgress(LyricsResolutionStage.SEARCHING, 0.04, "开始并行搜索 ${selected.size} 个歌词来源"))
        PluginLog.detail { "自动匹配 #$searchId 词源=${selected.size} 预缓存=${taskPool === precacheTasks}" }
        val completed = taskPool.collectProgressively(
            tasks = selected.map { provider ->
                {
                    resolveProvider(
                        provider,
                        query,
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(provider.automaticSearchBudgetMillis),
                        minimumQuality,
                        searchId,
                    ).also { result ->
                        PluginLog.detail { "自动匹配 #$searchId ${provider.source} 质量=${result?.document?.quality ?: "无"}" }
                    }
                }
            },
            snapshotDeadlineNanos = snapshotDeadlineNanos,
            completionDeadlineNanos = minOf(completionDeadlineNanos,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(fullTimeoutMillis)),
            snapshotWhen = { results, _ -> results.isNotEmpty() },
            stopWhen = { results, pending -> unbeatable(results, pending, selected, order) },
            onProgress = { results, pending ->
                val finished = selected.size - pending.size
                val pendingNames = pending.joinToString("、") { selected[it].source.displayName }
                val waiting = pendingNames.takeIf(String::isNotBlank)?.let { "；等待：$it" }.orEmpty()
                val best = LyricsSelectionPolicy.select(results.map(IndexedValue<FetchedLyrics>::value), order)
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
            selectResolved(snapshot, order)?.let(onSnapshot)
        }
        val resolved = selectResolved(completed, order)
        Telemetry.searchAuto(hit = resolved != null)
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

    fun searchManual(query: TrackQuery, keywords: String, source: LyricsSource?,
        onStatus: (ProviderSearchStatus) -> Unit = {}): List<CandidateScore> {
        val selected = if (source == null) {
            preferences().sources.filter { it != LyricsSource.LOCAL }.mapNotNull(providers::get)
        } else {
            listOfNotNull(providers[source])
        }
        PluginLog.info("手动搜索 词源=${source?.name ?: "全部"}")
        Telemetry.searchManual()
        return ManualLyricsSearch(providerTasks, manualCandidateInspector, preferences = preferences())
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
        manualCandidateInspector.inspect(candidates.filter { it.source.hasLyrics }.mapNotNull { candidate ->
            providers[candidate.source]?.let { ManualCandidateRequest(it, candidate) }
        }, report)
    }

    fun toCache(resolved: ResolvedLyrics): CachedLyrics = CachedLyrics(
        document = resolved.document,
        encoded = SpwLyricsEncoder.encode(resolved.document),
        savedAtEpochMs = clock.millis(),
        selectionKey = resolved.selectionKey,
        candidate = resolved.candidate.copy(qualityHint = resolved.document.quality),
    )

    private fun search(provider: LyricsProvider, query: TrackQuery, keywords: String): List<LyricsCandidate> {
        val started = System.nanoTime()
        return runCatching { provider.search(query, keywords) }
            .onSuccess { list ->
                val elapsed = (System.nanoTime() - started) / 1_000_000L
                Telemetry.sourceCall(provider.source, if (list.isEmpty()) SourceOutcome.EMPTY else SourceOutcome.OK, elapsed)
            }
            .onFailure { error ->
                val elapsed = (System.nanoTime() - started) / 1_000_000L
                if (error !is InterruptedException && !Thread.currentThread().isInterrupted) {
                    Telemetry.sourceCall(provider.source, SourceOutcome.ERROR, elapsed, error)
                }
                PluginLog.taskFailure("自动搜索失败 ${provider.source}", error)
            }.getOrDefault(emptyList())
    }




    private fun resolved(fetched: FetchedLyrics): ResolvedLyrics? =
        fetched.document.takeIf { it.lines.any { line -> line.text.isNotBlank() } }
            ?.let { ResolvedLyrics(fetched.candidate, it) }

    fun selectionPreferences(): LyricsPreferences = preferences()
    fun metadata(candidate: LyricsCandidate): LyricsCandidate = providers[candidate.source]?.metadata(candidate) ?: candidate
    fun selectionKey(): String = preferences().key
    fun canReplace(current: LyricsDocument, replacement: LyricsDocument): Boolean = LyricsSelectionPolicy.canReplace(current, replacement, preferences())
    fun shouldUpgrade(document: LyricsDocument): Boolean = preferences().canImprove(document)

    private fun selectResolved(completed: List<IndexedValue<FetchedLyrics>>, order: LyricsPreferences): ResolvedLyrics? =
        LyricsSelectionPolicy.select(completed.map(IndexedValue<FetchedLyrics>::value), order)?.let(::resolved)?.copy(selectionKey = order.key)

    private fun unbeatable(
        completed: List<IndexedValue<FetchedLyrics>>,
        pending: Set<Int>,
        selected: List<LyricsProvider>,
        order: LyricsPreferences,
    ): Boolean {
        val best = LyricsSelectionPolicy.select(completed.map { it.value }, order) ?: return false
        return pending.none { order.compare(selected[it].source, order.qualities.first(), best.candidate.source, best.document.quality) < 0 }
    }

    private fun resolveProvider(
        provider: LyricsProvider,
        query: TrackQuery,
        deadlineNanos: Long,
        minimumQuality: LyricsQuality,
        searchId: Long,
    ): FetchedLyrics? {
        val winner = findWinner(provider, query, deadlineNanos, searchId) ?: return null
        if (System.nanoTime() >= deadlineNanos) return null
        val document = fetchDocument(provider, winner)
            ?.takeIf { it.quality.rank >= minimumQuality.rank }
            ?: return null
        return FetchedLyrics(winner, document)
    }

    override fun close() {
        providerTasks.close()
        precacheTasks.close()
        providers.values.filterIsInstance<AutoCloseable>().forEach { provider -> runCatching { provider.close() } }
    }

    private fun fetchDocument(provider: LyricsProvider, candidate: LyricsCandidate): LyricsDocument? =
        runCatching { provider.fetch(candidate) }.onFailure {
            PluginLog.taskFailure("自动获取歌词失败 ${provider.source}", it)
        }.getOrNull()?.takeIf { it.lines.isNotEmpty() }

    private fun findWinner(
        provider: LyricsProvider,
        query: TrackQuery,
        deadlineNanos: Long,
        searchId: Long,
        accepts: (CandidateScore) -> Boolean = PreferredSourceMatchPolicy::accepts,
    ): LyricsCandidate? {
        val candidates = linkedMapOf<String, LyricsCandidate>()
        for (keywords in provider.automaticSearchQueries(query)) {
            if (System.nanoTime() >= deadlineNanos) break
            search(provider, query, keywords).forEach { candidates.putIfAbsent(it.remoteId, it) }
            val decision = MatchEngine.decide(query, candidates.values.toList(), accepts)
            PluginLog.debug {
                "自动匹配 #$searchId ${provider.source} 候选=${candidates.size} " +
                    "最高分=${decision.ranked.firstOrNull()?.score} 歧义=${decision.ambiguous} 通过=${decision.winner != null}"
            }
            decision.winner?.candidate?.let { return it }
        }
        return MatchEngine.decide(query, candidates.values.toList(), accepts).winner?.candidate
    }

    private companion object {
        const val PROVIDER_FINISH_ALLOWANCE_MILLIS = 8_000L
        const val FULL_SEARCH_TIMEOUT_MILLIS = 20_000L
    }
}
