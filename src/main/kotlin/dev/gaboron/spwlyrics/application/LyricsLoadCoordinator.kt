package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.availableParts
import dev.gaboron.spwlyrics.storage.CachedLyrics
import dev.gaboron.spwlyrics.storage.LyricsCache
import dev.gaboron.spwlyrics.storage.ManualOverride
import dev.gaboron.spwlyrics.storage.LyricsDelaySettings
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.codec.selectParts
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import dev.gaboron.spwlyrics.diagnostics.PluginPerformance

interface LyricsRefreshBridge {
    fun reloadCurrentLyrics(): Boolean
}

internal data class ManualLyricsSelection(val candidate: LyricsCandidate, val content: LyricsPlaybackContent = LyricsPlaybackContent())

class LyricsLoadCoordinator(
    private val cache: LyricsCache,
    private val resolver: LyricsResolver,
    private val refreshBridge: LyricsRefreshBridge,
    private val notify: (String) -> Unit = {},
    private val executor: ExecutorService = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "spw-lyrics-worker").apply { isDaemon = true }
    },
    private val delays: LyricsDelaySettings? = null,
    private val output: LyricsOutputRouter? = null,
    private val prepareQuery: (TrackQuery) -> TrackQuery = { it },
    private val performance: PluginPerformance = PluginPerformance(),
    private val defaultContentMode: () -> LyricsContentMode = { LyricsContentMode.DEFAULT },
) : AutoCloseable {
    private val refreshRetrier = LyricsRefreshRetrier(refreshBridge, notify)
    private val current = AtomicReference<TrackQuery?>()
    private val localLyrics = AtomicReference<Pair<String, LyricsDocument>?>()
    private val tasks = LyricsResolutionTasks(executor, performance = performance)
    private val qualityUpgradeAttempts = BackgroundAttemptGate(QUALITY_UPGRADE_RETRY_SECONDS)
    private val notifiedFailures = ConcurrentHashMap.newKeySet<String>()
    private val selectionLock = Any()
    private var playbackRendering: PlaybackRendering? = null
    private var selectionRevision = 0L
    private var trackGeneration = 0L
    @Volatile private var closed = false

    fun currentQuery(): TrackQuery? = current.get()

    fun currentLyrics(): CurrentLyricsSelection? = synchronized(selectionLock) {
        if (closed) return null
        val query = current.get() ?: return null
        val selected = output?.currentSelection()?.takeIf { it.query == query }
        CurrentLyricsSelection(query, selected?.document, delays?.get(query) ?: 0,
            tasks.contains(query.key) || tasks.contains(upgradeKey(query)), trackGeneration,
            selected != null && selected.document == null, cache.getSelection(query)?.embedded == true)
    }

    /** Restores the applied identity and its cached preview without requiring another provider request. */
    internal fun manualSelection(query: TrackQuery): ManualLyricsSelection? {
        val override = cache.getSelection(query)?.takeUnless { it.local } ?: return null
        val candidate = override.candidate ?: return null
        val cached = cache.getLyrics(query)?.takeIf { it.matches(candidate) }
        if (cached == null) return ManualLyricsSelection(candidate, override.content)
        val inspected = candidate.copy(qualityHint = cached.document.quality)
        resolver.rememberManual(ResolvedLyrics(inspected, cached.document, cached.selectionKey))
        return ManualLyricsSelection(inspected, override.content)
    }

    fun selectionChanged() {
        if (closed) return
        synchronized(selectionLock) { tasks.cancelAll() }
        current.get()?.takeUnless(::automaticWasSuperseded)?.let { query ->
            output?.withdraw(query)
            refreshOrNotify(query)
        }
    }

    fun contentChanged() {
        if (closed) return
        current.get()?.takeUnless(::automaticWasSuperseded)?.let(::refreshOrNotify)
    }

    fun onLoad(
        query: TrackQuery,
        phase: LyricsLoadPhase,
        replacementPolicy: AutomaticReplacementPolicy,
        localTtml: (() -> LyricsDocument?)? = null,
        localEmbedded: (() -> LyricsDocument?)? = null,
        localSidecar: ((String) -> LyricsDocument?)? = null,
    ): String? {
        val expectedRevision = synchronized(selectionLock) {
            if (closed) return null
            val previous = current.getAndSet(query)
            val externalChanged = query.isExternalPlayback && previous != query
            if (previous?.key != query.key || externalChanged) {
                selectionRevision++
                trackGeneration++
                if (externalChanged) tasks.cancelAll() else tasks.cancelExcept(query.key, upgradeKey(query))
            }
            selectionRevision
        }
        PluginLog.detail { "加载歌词 阶段=$phase 策略=$replacementPolicy 外部播放=${query.isExternalPlayback}" }
        val override = cache.getSelection(query)
        return synchronized(selectionLock) {
            if (closed || !isCurrent(query) || selectionRevision != expectedRevision) return@synchronized null
            if (phase == LyricsLoadPhase.BEFORE_LOCAL) {
                val local = when {
                    override?.embedded == true -> localEmbedded?.invoke()
                    override?.sidecarExtension != null -> localSidecar?.invoke(override.sidecarExtension)
                    override?.candidate == null -> localTtml?.invoke()
                    else -> null
                }
                localLyrics.set(local?.let { query.key to it })
                if (local != null) {
                    selectionRevision++
                    tasks.cancel(query.key)
                    tasks.cancel(upgradeKey(query))
                    PluginLog.detail { "本地歌词 格式=${local.format}" }
                    return@synchronized render(query, local)
                }
            } else if (override?.candidate == null) {
                // Reuse the local TTML document if SPW also invokes its after-missing hook.
                localLyrics.get()?.takeIf { it.first == query.key }?.let { return@synchronized render(query, it.second) }
            }
            if (override?.local == true) return@synchronized followHost(query)
            val automaticLoadAllowed = replacementPolicy.allowsAutomaticLoad(phase)
            if (override?.candidate == null && !automaticLoadAllowed) return@synchronized followHost(query)
            cache.getLyrics(query)?.takeIf { usableCache(it, override?.candidate) }?.let { cached ->
                PluginLog.detail { "命中缓存 ${cached.document.source} ${cached.document.quality}" }
                notifiedFailures.remove(query.key)
                if (override?.candidate == null && !tasks.contains(query.key)) {
                    startQualityUpgradeIfNeeded(query, resolvedFromCache(query, cached))
                }
                val playback = playbackLyrics(cached, override?.takeIf { it.candidate != null }?.content ?: defaultContentMode().content)
                return@synchronized render(query, playback.document, playback.encoded)
            }
            PluginLog.detail { "无可用缓存，开始加载 手动选择=${override?.candidate != null}" }
            startLoad(query, override?.takeIf { it.candidate != null })
            // Delivery takes the same lock, so a fast result follows this initial handback.
            followHost(query)
        }
    }

    /** Warms disk entries and shares an unfinished speculative search with later playback. */
    fun precache(query: TrackQuery, hasLocalLyrics: Boolean = false): Future<*>? {
        if (closed) return null
        val override = cache.getSelection(query)
        if (override?.local == true) return null
        if (override?.candidate == null && hasLocalLyrics) return null
        if (cache.getLyrics(query)?.let { usableCache(it, override?.candidate) } == true) return null
        return startLoad(query, override?.takeIf { it.candidate != null }, background = true)
    }

    fun searchManual(query: TrackQuery, keywords: String, source: dev.gaboron.spwlyrics.domain.LyricsSource?,
        onStatus: (dev.gaboron.spwlyrics.domain.ProviderSearchStatus) -> Unit = {}) =
        resolver.searchManual(query, keywords, source, onStatus)

    fun preview(candidate: LyricsCandidate): ResolvedLyrics? = resolver.fetchManual(candidate)

    /** Previews automatic matching without applying lyrics or changing a manual/local override. */
    fun previewAutomatic(query: TrackQuery): ResolvedLyrics? {
        val selectionKey = resolver.selectionKey()
        val cached = cache.getLyrics(query)?.takeIf { it.selectionKey == selectionKey }
        val resolved = cached?.candidate?.let { ResolvedLyrics(it, cached.document, cached.selectionKey) }
            ?: resolver.resolveAutomaticFully(prepareQuery(query))
        return resolved?.takeIf { it.selectionKey == resolver.selectionKey() }?.also(resolver::rememberManual)
    }

    internal fun applyManual(query: TrackQuery, candidate: LyricsCandidate, content: LyricsPlaybackContent): Boolean {
        val expectedRevision = synchronized(selectionLock) {
            if (closed || !isCurrent(query)) return false
            ++selectionRevision
        }
        tasks.cancel(upgradeKey(query))
        val resolved = resolver.fetchManual(candidate) ?: return false
        val available = resolved.document.availableParts()
        require(content.parts.any { it in available }) { "所选内容在这份歌词中不可用。" }
        val cached = resolver.toCache(resolved)
        val rendering = preparePlaybackRendering(cached, content)
        synchronized(selectionLock) {
            if (closed || !isCurrent(query) || selectionRevision != expectedRevision) return false
            check(
                cache.applyManualOverride(
                    query,
                    ManualOverride(
                        local = false,
                        source = candidate.source,
                        candidate = candidate,
                        parts = content.parts,
                        romanizationFirst = content.romanizationFirst,
                    ),
                ),
            ) { MANUAL_OVERRIDE_SAVE_FAILURE }
            tasks.cancel(query.key)
            tasks.cancel(upgradeKey(query))
            cache.putLyrics(query, cached)
            PluginLog.info("已应用手动选择 ${candidate.source} ${cached.document.quality}")
            playbackRendering = rendering
            offer(query, rendering.playback.document)
            notifiedFailures.remove(query.key)
            refreshOrNotify(query)
        }
        return true
    }

    fun useLocal(query: TrackQuery): Boolean {
        if (!isCurrent(query)) return false
        synchronized(selectionLock) {
            if (!isCurrent(query)) return false
            check(cache.applyManualOverride(query, ManualOverride(local = true))) { MANUAL_OVERRIDE_SAVE_FAILURE }
            selectionRevision++
            tasks.cancel(query.key)
            tasks.cancel(upgradeKey(query))
            PluginLog.info("切回本地歌词")
            notifiedFailures.remove(query.key)
            output?.followHost(query)
            refreshOrNotify(query)
        }
        return true
    }

    fun useAutomatic(query: TrackQuery): Boolean {
        if (!isCurrent(query)) return false
        synchronized(selectionLock) {
            if (!isCurrent(query)) return false
            check(cache.clearManualOverride(query)) { MANUAL_OVERRIDE_SAVE_FAILURE }
            selectionRevision++
            tasks.cancel(query.key)
            tasks.cancel(upgradeKey(query))
            qualityUpgradeAttempts.clear(query.key)
            PluginLog.info("恢复自动匹配")
            cache.removeLyrics(query)
            output?.withdraw(query)
            notifiedFailures.remove(query.key)
            startLoad(query, null)
        }
        return true
    }

    fun setDelay(query: TrackQuery, delayMs: Int): Boolean = synchronized(selectionLock) {
        if (closed || !isCurrent(query)) return false
        val settings = delays ?: return false
        settings.set(query, delayMs)
        output?.setDelay(query, delayMs)
        refreshOrNotify(query)
        return true
    }

    /** An explicit write selects its file rather than a higher-priority, unchanged sidecar. */
    fun savedLyrics(query: TrackQuery, sidecarExtension: String? = null) = updateSavedLyrics(query) {
        if (sidecarExtension == null) cache.selectSavedLyrics(query) else cache.selectSavedSidecar(query, sidecarExtension)
    }

    fun restoredLocalLyrics(query: TrackQuery) = updateSavedLyrics(query) { cache.clearSavedLyrics(query) }

    private fun updateSavedLyrics(query: TrackQuery, select: () -> Boolean) {
        synchronized(selectionLock) {
            if (closed) return
            // A path-only record survives a later library rescan that changes title/artist tags.
            if (!select()) {
                PluginLog.warning("保存本地歌词锁定状态失败")
                notify(MANUAL_OVERRIDE_SAVE_FAILURE)
            }
            tasks.cancel(query.key)
            tasks.cancel(upgradeKey(query))
            current.get()?.takeIf { it.path == query.path }?.let { active ->
                selectionRevision++
                tasks.cancel(active.key)
                tasks.cancel(upgradeKey(active))
                localLyrics.set(null)
                output?.withdraw(active)
                refreshOrNotify(active)
            }
        }
    }

    private fun followHost(query: TrackQuery): String? {
        PluginLog.detail { "交回宿主加载歌词" }
        if (isCurrent(query)) output?.followHost(query)
        return null
    }

    private fun startLoad(query: TrackQuery, manual: ManualOverride?, background: Boolean = false): Future<*> =
        tasks.start(query.key, background) { isActive ->
            try {
                if (manual == null) {
                    val prepared = prepareQuery(query)
                    if (!isActive()) return@start
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(INITIAL_RESOLUTION_SECONDS)
                    val final = resolver.resolveAutomaticProgressively(prepared, deadline, background) { interim ->
                        applyAutomaticResult(query, interim, isActive)
                    }
                    if (isActive()) {
                        if (final != null) applyAutomaticResult(query, final, isActive)
                        else recordAutomaticFailure(query)
                    }
                } else {
                    val fetched = resolver.fetchManual(checkNotNull(manual.candidate)) ?: return@start
                    val available = fetched.document.availableParts()
                    if (manual.parts.none { it in available }) return@start
                    val cached = resolver.toCache(fetched)
                    val rendering = preparePlaybackRendering(cached, manual.content)
                    synchronized(selectionLock) {
                        if (!isActive() || cache.getSelection(query) != manual) return@start
                        if (query.isExternalPlayback && !isCurrent(query)) return@start
                        cache.putLyrics(query, cached)
                        notifiedFailures.remove(query.key)
                        if (current.get()?.key == query.key) {
                            playbackRendering = rendering
                            offer(query, rendering.playback.document)
                            refreshOrNotify(query)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (failure: Exception) {
                if (isActive()) PluginLog.taskFailure("加载歌词异常 预缓存=$background", failure)
                if (isActive() && manual == null) recordAutomaticFailure(query)
            }
        }

    private fun CachedLyrics.matches(candidate: LyricsCandidate): Boolean =
        this.candidate?.let { it.source == candidate.source && it.remoteId == candidate.remoteId } == true

    private fun usableCache(cached: CachedLyrics, manual: LyricsCandidate?): Boolean =
        if (manual != null) cached.matches(manual) else cached.selectionKey == resolver.selectionKey()

    private data class PlaybackRendering(val original: CachedLyrics, val content: LyricsPlaybackContent, val playback: CachedLyrics)

    private fun preparePlaybackRendering(cached: CachedLyrics, content: LyricsPlaybackContent): PlaybackRendering {
        val selected = cached.document.selectParts(content.parts, content.romanizationFirst)
        val playback = if (selected === cached.document) cached
            else cached.copy(document = selected, encoded = SpwLyricsEncoder.encode(selected))
        return PlaybackRendering(cached, content, playback)
    }

    // Disk and the inspector keep the complete candidate so a partial application can be edited later.
    private fun playbackLyrics(cached: CachedLyrics, content: LyricsPlaybackContent): CachedLyrics =
        (playbackRendering?.takeIf { it.original === cached && it.content == content }
            ?: preparePlaybackRendering(cached, content).also { playbackRendering = it }).playback

    private fun applyAutomaticResult(query: TrackQuery, result: ResolvedLyrics, isActive: () -> Boolean) = synchronized(selectionLock) {
        if (closed || !isActive()) return@synchronized
        if (query.isExternalPlayback && !isCurrent(query)) return@synchronized
        if (automaticWasSuperseded(query)) return@synchronized
        if (result.selectionKey != resolver.selectionKey()) return@synchronized
        val cached = cache.getLyrics(query)?.takeIf { it.selectionKey == result.selectionKey }
        if (cached != null && !resolver.canReplace(query, resolvedFromCache(query, cached), result)) return@synchronized
        if (cached?.document == result.document) return@synchronized
        val resolved = resolver.toCache(result)
        cache.putLyrics(query, resolved)
        PluginLog.detail { "自动写入缓存 ${result.document.source} ${result.document.quality}" }
        notifiedFailures.remove(query.key)
        if (current.get()?.key == query.key) {
            offer(query, playbackLyrics(resolved, defaultContentMode().content).document)
            refreshOrNotify(query)
        }
    }

    private fun startQualityUpgradeIfNeeded(query: TrackQuery, resolved: ResolvedLyrics) {
        if (!resolver.shouldUpgrade(resolved.document, query.durationMs)) return
        if (tasks.contains(upgradeKey(query)) || !qualityUpgradeAttempts.allow(query.key, force = false)) return
        tasks.start(upgradeKey(query)) { isActive ->
            if (automaticWasSuperseded(query)) return@start
            val upgraded = resolver.resolveAutomaticFully(prepareQuery(query))
            if (!isActive() || automaticWasSuperseded(query)) return@start
            val cached = cache.getLyrics(query) ?: return@start
            if (cached.document != resolved.document) return@start
            if (upgraded != null && resolver.canReplace(query, resolvedFromCache(query, cached), upgraded)) {
                applyAutomaticResult(query, upgraded, isActive)
            }
        }
    }

    private fun upgradeKey(query: TrackQuery): String = "${query.key}/upgrade"

    private fun resolvedFromCache(query: TrackQuery, cached: CachedLyrics): ResolvedLyrics = ResolvedLyrics(
        candidate = cached.candidate ?: LyricsCandidate(
            source = cached.document.source,
            remoteId = "",
            title = query.title,
            artists = query.artists,
            album = query.album,
            durationMs = query.durationMs,
            externalIds = query.externalIds,
        ),
        document = cached.document,
        selectionKey = cached.selectionKey,
    )

    private fun recordAutomaticFailure(query: TrackQuery) {
        if (automaticWasSuperseded(query)) return
        notifyAutomaticFailure(query)
    }

    private fun automaticWasSuperseded(query: TrackQuery): Boolean =
        cache.getSelection(query)?.let { it.local || it.candidate != null } == true

    private fun notifyAutomaticFailure(query: TrackQuery) {
        if (isCurrent(query) && notifiedFailures.add(query.key)) {
            PluginLog.warning("当前歌曲自动加载失败")
            notify("自动加载歌词失败，可手动搜索，或在插件配置中导出日志。")
        }
    }

    private fun refreshOrNotify(query: TrackQuery) {
        refreshRetrier.refresh { current.get()?.key == query.key }
    }

    private fun render(query: TrackQuery, document: LyricsDocument, encoded: String? = null): String? {
        if (!isCurrent(query)) return null
        val delay = delays?.get(query) ?: 0
        if (output != null) return output.render(query, document, delay, encoded)
        return SpwLyricsEncoder.playbackSpl(document, delay, query.durationMs, encoded)
    }

    private fun offer(query: TrackQuery, document: LyricsDocument) {
        if (isCurrent(query)) output?.offer(query, document, delays?.get(query) ?: 0)
    }

    private fun isCurrent(query: TrackQuery): Boolean = current.get()?.let {
        it.key == query.key && it.playbackSessionId == query.playbackSessionId &&
            it.playbackTrackRevision == query.playbackTrackRevision && it.playbackObjectName == query.playbackObjectName &&
            (!query.isExternalPlayback || it == query)
    } == true

    override fun close() {
        synchronized(selectionLock) {
            closed = true
            current.set(null)
            tasks.close()
        }
        localLyrics.set(null)
        output?.close()
        resolver.close()
    }

    private companion object {
        const val INITIAL_RESOLUTION_SECONDS = 10L
        const val QUALITY_UPGRADE_RETRY_SECONDS = 60L
        const val MANUAL_OVERRIDE_SAVE_FAILURE = "无法保存手动匹配记录，请检查缓存目录中的“手动匹配.json”是否损坏、写入权限或剩余磁盘空间。"
    }
}
