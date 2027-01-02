package dev.gaboron.spwlyrics.integration

import io.github.gaboron.spwhooks.HookPointCache
import io.github.gaboron.spwhooks.lyrics.HostPlaybackClock

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.application.ChorusCoordinator
import dev.gaboron.spwlyrics.application.ChorusResolver
import dev.gaboron.spwlyrics.application.LyricsLoadPhase
import dev.gaboron.spwlyrics.application.LyricsLoadCoordinator
import dev.gaboron.spwlyrics.application.LyricsBatchProcessor
import dev.gaboron.spwlyrics.application.LyricsResolver
import dev.gaboron.spwlyrics.application.LyricsPrecache
import dev.gaboron.spwlyrics.application.LyricsOutputRouter
import dev.gaboron.spwlyrics.application.LyricsRefreshBridge
import dev.gaboron.spwlyrics.application.LyricsStartupRecovery
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.codec.MetadataTimedLyricsReader
import dev.gaboron.spwlyrics.codec.sourceAttributionLinks
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.provider.AmllProvider
import dev.gaboron.spwlyrics.provider.KugouMusicProvider
import dev.gaboron.spwlyrics.provider.KuwoMusicProvider
import dev.gaboron.spwlyrics.provider.LocalLyricsProvider
import dev.gaboron.spwlyrics.provider.LrclibProvider
import dev.gaboron.spwlyrics.provider.LunaBeatProvider
import dev.gaboron.spwlyrics.provider.NeteaseMusicProvider
import dev.gaboron.spwlyrics.provider.PetitLyricsProvider
import dev.gaboron.spwlyrics.provider.ProviderHttpClient
import dev.gaboron.spwlyrics.provider.QqMusicProvider
import dev.gaboron.spwlyrics.provider.SodaMusicProvider
import dev.gaboron.spwlyrics.provider.UnisonProvider
import dev.gaboron.spwlyrics.provider.AppleMusicProvider
import dev.gaboron.spwlyrics.provider.LrcShareProvider
import dev.gaboron.spwlyrics.provider.MusicBrainzProvider
import dev.gaboron.spwlyrics.storage.FileChorusCache
import dev.gaboron.spwlyrics.storage.FileLyricsCache
import dev.gaboron.spwlyrics.integration.generationengine.GenerationEngine
import dev.gaboron.spwlyrics.integration.generationui.GenerationController
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchOperations
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorOperations
import dev.gaboron.spwlyrics.integration.metadataui.MetadataFilePicker
import dev.gaboron.spwlyrics.integration.workspace.LyricsWorkspace
import dev.gaboron.spwlyrics.integration.workspace.LyricsWorkspaceSession
import dev.gaboron.spwlyrics.integration.workspace.LyricsToolPage
import dev.gaboron.spwlyrics.integration.hostui.HostUiIntegration
import dev.gaboron.spwlyrics.storage.FileLyricsDelaySettings
import dev.gaboron.spwlyrics.storage.FileTimingCalibrationStore
import dev.gaboron.spwlyrics.storage.LyricsUiStateStore
import dev.gaboron.spwlyrics.integration.tutorialui.TutorialPreferences
import dev.gaboron.spwlyrics.integration.tutorialui.TutorialKind
import java.time.Duration
import dev.gaboron.spwlyrics.diagnostics.LogFiles
import dev.gaboron.spwlyrics.diagnostics.LogWriter
import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.diagnostics.PluginPerformance
import dev.gaboron.spwlyrics.diagnostics.PluginPerformance.Operation
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import dev.gaboron.spwlyrics.storage.PluginData

object PluginRuntime {
    @Volatile private var session: PluginRuntimeSession? = null

    @Synchronized
    fun install(pluginVersion: String, spwVersion: String) {
        if (session != null) return
        val started = System.nanoTime()
        val next = PluginRuntimeSession(pluginVersion)
        PluginLog.attach(next.logs)
        try {
            PluginLog.info("启动 SPW Lyrics $pluginVersion / SPW $spwVersion / Java ${Runtime.version().feature()}")
            next.install()
            session = next
            next.recoverCurrentLyrics()
        } catch (error: Throwable) {
            PluginLog.warning("插件启动失败", error)
            if (session === next) session = null
            runCatching { next.close() }.onFailure(error::addSuppressed)
            throw error
        } finally {
            next.performance.record(Operation.START, System.nanoTime() - started)
            next.performance.report("start")
            if (session !== next) next.closeLogs()
        }
    }

    @Synchronized
    fun close() {
        val previous = session ?: return
        session = null
        try { previous.performance.measure(Operation.STOP) { previous.close() } }
        finally {
            previous.performance.report("stop")
            previous.closeLogs()
        }
    }

    fun beforeLoad(item: PlaybackExtensionPoint.MediaItem) = session?.beforeLoad(item)
    fun afterLocalLyricsMissing(item: PlaybackExtensionPoint.MediaItem) = session?.afterLocalLyricsMissing(item)
    fun currentQuery() = session?.currentQuery()
    fun openManualSearch() { session?.openManualSearch() }
    fun openBatchProcessing() { session?.openBatchProcessing() }
    fun openMetadataEditor() { session?.openMetadataEditor() }
    fun openWorkspace() { session?.openWorkspace() }
    fun timingSeeked(position: Long = -1L) { session?.timingSeeked(position) }
    fun playbackStateChanged(state: PlaybackExtensionPoint.State) { session?.playbackStateChanged(state) }
    fun playbackPlayingChanged(playing: Boolean) { session?.playbackPlayingChanged(playing) }
    fun playbackPositionUpdated(position: Long) { session?.playbackPositionUpdated(position) }
    fun openCacheFolder() { session?.openCacheFolder() }
    fun exportLogs() { session?.exportLogs() }
    fun openSponsor() { session?.openSponsor() }
    fun resetTutorials() { session?.resetTutorials() }
}

/** Callbacks capture this enable's objects, never a later enable's global state. */
private class PluginRuntimeSession(private val pluginVersion: String) : AutoCloseable {
    private val root = PluginData.root
    val logs = LogWriter(LogFiles(root))
    private val exporting = AtomicBoolean()
    val performance = PluginPerformance()
    @Volatile private var closed = false
    private val maintenance = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "spw-lyrics-maintenance").apply { isDaemon = true }
    }
    @Volatile private var coordinator: LyricsLoadCoordinator? = null
    @Volatile private var chorusCoordinator: ChorusCoordinator? = null
    @Volatile private var lyricsCache: FileLyricsCache? = null
    @Volatile private var startupRecovery: LyricsStartupRecovery? = null
    @Volatile private var batchProcessor: LyricsBatchProcessor? = null
    @Volatile private var precache: LyricsPrecache? = null
    @Volatile private var workspace: LyricsWorkspace? = null
    private var lyricGeneration: GenerationController? = null
    @Volatile private var timingPlayback: SpwTimingPlayback? = null
    @Volatile private var hostUi: HostUiIntegration? = null
    @Volatile private var currentLyricsApi: CurrentLyricsBridge? = null
    @Volatile private var localApiAdapter: LocalApiAdapter? = null
    @Volatile private var localApiService: dev.gaboron.spwlyrics.localapi.LocalApiService? = null
    @Volatile private var settings: PluginSettings? = null
    @Volatile private var cacheFolderOpener: CacheFolderOpener? = null
    @Volatile private var resetTutorialState: (() -> Boolean)? = null
    private val externalPlayback = ExternalPlaybackClient()
    @Volatile private var externalTrack: ExternalPlayback? = null
    private var externalSourceRevision = -1L
    private data class ExternalOriginal(val identity: String, val revision: Long, val document: LyricsDocument?)
    @Volatile private var externalOriginal: ExternalOriginal? = null
    private var hostRestorePending = false
    private var hostRestoreAt = 0L
    private val cacheWorker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "spw-lyrics-cache").apply { isDaemon = true }
    }
    private val libraryTracks = SpwLibraryTrackSource { externalPlayback.snapshot()?.toQuery() }
    private val localTtmlLyrics = LocalTtmlLyricsLoader()

    @Synchronized
    @OptIn(UnstableSpwWorkshopApi::class)
    fun install() {
        if (coordinator != null) return
        val cacheDirectory = root.resolve("cache")
        val (cache, delays) = performance.measure(Operation.STORAGE) {
            FileLyricsCache(cacheDirectory) to FileLyricsDelaySettings(root.resolve("歌词延迟"))
        }
        lyricsCache = cache
        val chorusCache = FileChorusCache(cacheDirectory)
        val uiState by lazy { LyricsUiStateStore(root.resolve("界面状态.properties")) }
        resetTutorialState = { uiState.resetTutorials() }
        cacheFolderOpener = CacheFolderOpener(cacheDirectory)
        settings = performance.measure(Operation.CONFIG) { PluginSettings(WorkshopApi.manager.createConfigManager(), {
            if (closed) return@PluginSettings
            java.awt.EventQueue.invokeLater { workspace?.session?.manual?.reloadEnabledSources() }
            coordinator?.selectionChanged()
            coordinator?.currentQuery()?.let { precache?.trackChanged(it, force = true) }
        }, ::toastWarning, performance, onContentChanged = {
            if (closed) return@PluginSettings
            java.awt.EventQueue.invokeLater { workspace?.session?.manual?.reloadDefaultContent() }
            coordinator?.contentChanged()
        }, onLogLevel = logs::configure, onLocalApiEnabledChanged = { enabled ->
            if (!closed) localApiService?.setEnabled(enabled, persist = false)
        }) }
        val defaultContentMode = { settings?.defaultLyricsContent() ?: LyricsContentMode.DEFAULT }
        val http = performance.measure(Operation.HTTP) { ProviderHttpClient() }
        val neteaseProvider = performance.measure(Operation.NETEASE) { NeteaseMusicProvider(http) }
        val providers = performance.measure(Operation.PROVIDERS) {
            listOf(
                performance.measure(Operation.AMLL) {
                    AmllProvider(
                        cache.indexDirectory("AMLL"),
                        ProviderHttpClient(requestTimeout = Duration.ofSeconds(6)),
                        indexHttp = ProviderHttpClient(connectTimeout = Duration.ofSeconds(5), requestTimeout = Duration.ofSeconds(30)),
                    )
                },
                performance.measure(Operation.QQ) {
                    QqMusicProvider(ProviderHttpClient(connectTimeout = Duration.ofSeconds(3), requestTimeout = Duration.ofSeconds(8)))
                },
                performance.measure(Operation.LRCLIB) { LrclibProvider(http, pluginVersion) },
                performance.measure(Operation.LUNABEAT) {
                    LunaBeatProvider(
                        cache.indexDirectory("LunaBeat"),
                        ProviderHttpClient(requestTimeout = Duration.ofSeconds(6)),
                        indexHttp = ProviderHttpClient(connectTimeout = Duration.ofSeconds(5), requestTimeout = Duration.ofSeconds(30)),
                    )
                },
                performance.measure(Operation.KUGOU) { KugouMusicProvider(http) },
                performance.measure(Operation.UNISON) { UnisonProvider(http) },
                neteaseProvider,
                performance.measure(Operation.SODA) { SodaMusicProvider(http) },
                performance.measure(Operation.KUWO) { KuwoMusicProvider(http) },
                performance.measure(Operation.APPLE) { AppleMusicProvider(http) },
                performance.measure(Operation.PETITLYRICS) { PetitLyricsProvider(http) },
                performance.measure(Operation.LRCSHARE) {
                    LrcShareProvider(
                        ProviderHttpClient(connectTimeout = Duration.ofSeconds(5), requestTimeout = Duration.ofSeconds(12)),
                        cache.indexDirectory("LrcShare"),
                    )
                },
                performance.measure(Operation.MUSICBRAINZ) { MusicBrainzProvider(http, pluginVersion) },
                performance.measure(Operation.LOCAL) { LocalLyricsProvider() },
            )
        }
        chorusCoordinator = ChorusCoordinator(
            cache = chorusCache,
            resolver = ChorusResolver(neteaseProvider, prepareQuery = libraryTracks::prepare),
            onResolved = { resolvedQuery, _ ->
                if (!closed && isCurrentTrack(resolvedQuery)) {
                    localApiService?.notifyStateChanged()
                }
            },
        )
        val resolver = performance.measure(Operation.RESOLVER) {
            LyricsResolver(providers, preferences = { settings?.lyricsPreferences() ?: dev.gaboron.spwlyrics.domain.LyricsPreferences() })
        }
        val hostRefreshBridge = ReflectiveLyricsRefreshBridge()
        val refreshBridge = object : LyricsRefreshBridge {
            override fun reloadCurrentLyrics(): Boolean {
                val track = externalPlayback.snapshot()
                if (track != null) {
                    loadExternal(track)
                    return true
                }
                return hostRefreshBridge.reloadCurrentLyrics()
            }
        }
        startupRecovery = LyricsStartupRecovery(maintenance, libraryTracks::current, refreshBridge) {
            SpwLyricsExtension.discovered
        }
        val output = LyricsOutputRouter(
            sink = JmxLyricsOutput(external = externalPlayback),
            isCurrent = ::isCurrentPlaybackOutput,
        )
        coordinator = performance.measure(Operation.COORDINATOR) { LyricsLoadCoordinator(
            cache = cache,
            resolver = resolver,
            refreshBridge = refreshBridge,
            notify = ::toastWarning,
            delays = delays,
            output = output,
            prepareQuery = libraryTracks::prepare,
            performance = performance,
            defaultContentMode = defaultContentMode,
        ) }
        precache = LyricsPrecache(
            loadLibrary = libraryTracks::loadForPrecache,
            prepare = { query ->
                coordinator?.precache(query)
            },
            enabled = { settings?.automaticReplacementPolicy() == AutomaticReplacementPolicy.ALWAYS },
            performance = performance,
        )
        val afterMetadataSaved: (dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot, Boolean) -> Unit = { snapshot, lyricsChanged ->
            val path = snapshot.path
            val current = currentQuery()
            val isCurrent = current != null && runCatching { java.nio.file.Path.of(current.path).toRealPath() == path }.getOrDefault(false)
            val savedChorus = dev.gaboron.spwlyrics.domain.TrackChorus.parseRange(
                snapshot.metadata[dev.gaboron.spwlyrics.domain.AudioMetadataField.CHORUS],
                source = LyricsSource.LOCAL,
            )
            if (isCurrent) {
                chorusCoordinator?.syncSavedLocal(current, savedChorus)
                localApiService?.notifyStateChanged()
            }
            localTtmlLyrics.invalidate(path.toString())
            if (lyricsChanged) {
                val query = if (isCurrent) current else TrackQuery("", emptyList(), "", path = path.toString())
                coordinator?.savedLyrics(query)
                java.awt.EventQueue.invokeLater { workspace?.session?.manual?.localLyricsSaved(query.path) }
            } else if (isCurrent) {
                check(refreshBridge.reloadCurrentLyrics()) { "请切换歌曲后重新播放以加载内嵌歌词。" }
            }
        }
        val batch = LyricsBatchProcessor(
            loadLibrary = libraryTracks::load,
            cache = cache,
            resolver = resolver,
            metadataWriter = dev.gaboron.spwlyrics.application.BatchMetadataWriter(
                resolver,
                afterLyricsSaved = { afterMetadataSaved(it, true) },
                resolveChorus = { query, candidate -> chorusCoordinator?.resolveOnline(query, candidate) },
            ),
        )
        batchProcessor = batch
        val describeBatchFailure: (Throwable) -> String = { error ->
            PluginLog.taskFailure("批量管理操作失败", error)
            if (error is PluginPermissionDeniedException) "请在 SPW 的插件权限中授予曲库读取权限后重试。"
            else "批量处理失败：${error.message ?: "未知错误"}"
        }
        val metadataOperations = object : MetadataEditorOperations {
            override fun lyricsFormat() = MetadataLyricsFormat.fromStorageValue(uiState.lyricsFormat())
            override fun saveLyricsFormat(format: MetadataLyricsFormat) = uiState.rememberLyricsFormat(format.storageValue)
            override fun currentAudioPath() = currentQuery()?.path?.takeIf(String::isNotBlank)
            override fun chooseAudioFile() = MetadataFilePicker.audio()
            override fun chooseLyricsFile() = MetadataFilePicker.lyrics()
            override fun chooseCoverFile() = MetadataFilePicker.cover()
            override fun openSearch(query: TrackQuery) { workspace?.searchMetadata(query) }
            override fun afterSave(snapshot: dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot, lyricsChanged: Boolean) {
                afterMetadataSaved(snapshot, lyricsChanged)
            }
        }
        val manualOperations = object : ManualSearchOperations {
            override fun candidateSort() = uiState.candidateSort()
            override fun saveCandidateSort(value: String) = uiState.rememberCandidateSort(value)
            override fun searchSource() = uiState.searchSource()
            override fun saveSearchSource(value: String?) = uiState.rememberSearchSource(value)
            override fun defaultContentMode() = defaultContentMode.invoke()
            override fun enabledSources() = settings?.lyricsPreferences()?.enabledSources
                ?: dev.gaboron.spwlyrics.domain.LyricsPreferences.DEFAULT_ENABLED_SOURCES
            override fun applied(query: TrackQuery) = coordinator?.manualSelection(query)
            override fun currentLyrics(query: TrackQuery): LyricsDocument? {
                val selection = coordinator?.currentLyrics()?.takeIf { it.query == query } ?: return null
                val raw = selection.document ?: if (query.isExternalPlayback) {
                    externalPlayback.snapshot()?.takeIf { it.identity == externalTrackIdentity(query) }?.let(::originalExternalLyrics)
                } else {
                    localTtmlLyrics.original(query.path, selection.embedded)
                }
                return raw?.let {
                    if (selection.delayMs != 0) dev.gaboron.spwlyrics.codec.LyricsTimingOffset.shift(it, selection.delayMs) else it
                }
            }
            override fun currentQuery() = this@PluginRuntimeSession.currentQuery()
            override fun search(query: TrackQuery, keywords: String, source: LyricsSource?, onStatus: (ProviderSearchStatus) -> Unit) =
                checkNotNull(coordinator) { "歌词搜索尚未启用。" }.searchManual(query, keywords, source, onStatus)
            override fun preview(candidate: LyricsCandidate) = coordinator?.preview(candidate)
            override fun automatic(query: TrackQuery) = coordinator?.previewAutomatic(query)
            override fun inspect(candidates: List<LyricsCandidate>, report: (LyricsCandidate) -> Unit) = resolver.inspectManual(candidates, report)
            override fun apply(query: TrackQuery, candidate: LyricsCandidate, content: LyricsPlaybackContent) =
                (isCurrentTrack(query) && coordinator?.applyManual(query, candidate, content) == true).also {
                    if (it) {
                        if (candidate.source == LyricsSource.NETEASE) chorusCoordinator?.ensure(query, candidate)
                        localApiService?.notifyStateChanged()
                    }
                }
            override fun useLocal(query: TrackQuery) = (isCurrentTrack(query) && coordinator?.useLocal(query) == true).also {
                if (it) localApiService?.notifyStateChanged()
            }
            override fun useAutomatic(query: TrackQuery) = (isCurrentTrack(query) && coordinator?.useAutomatic(query) == true).also {
                if (it) localApiService?.notifyStateChanged()
            }
            override fun delay(query: TrackQuery) = delays.get(query)
            override fun setDelay(query: TrackQuery, delayMs: Int) =
                (isCurrentTrack(query) && coordinator?.setDelay(query, delayMs) == true).also {
                    if (it) localApiService?.notifyStateChanged()
                }
            override fun metadata(candidate: LyricsCandidate) = resolver.metadata(candidate)
            override fun chorus(query: TrackQuery) = chorusCoordinator?.resolveOnline(query)
            override fun candidateChorus(candidate: LyricsCandidate, durationMs: Long?) =
                chorusCoordinator?.fetchCandidateChorus(candidate, durationMs)
            override fun editMetadata(query: TrackQuery, candidate: LyricsCandidate, document: LyricsDocument?, preserveDraft: Boolean) {
                check(!query.isExternalPlayback && localMediaPath(query.path) != null) {
                    "外部音源的歌词选择保存在插件中。写入文件请先打开本地歌曲。"
                }
                workspace?.importSearch(query, candidate, document, preserveDraft)
            }
        }
        val hostClock = HostPlaybackClock()
        val timingTransport = SpwTimingPlayback(hostClock).also { timingPlayback = it }
        val ffmpeg = BundledFfmpeg(root.resolve("音频解码器"))
        val calibration by lazy { FileTimingCalibrationStore(root.resolve("打轴输入校准.properties")) }
        val tutorialPreferences = object : TutorialPreferences {
            override fun completed(kind: TutorialKind) = uiState.tutorialCompleted(kind.storageKey)
            override fun saveCompleted(kind: TutorialKind, value: Boolean) = uiState.rememberTutorialCompleted(kind.storageKey, value)
            override fun claimSponsorTutorial(kind: TutorialKind) = uiState.claimSponsorTutorial(kind.storageKey)
        }
        val generation = GenerationController(
            root,
            currentTrack = ::currentQuery,
            preferences = uiState,
            engine = GenerationEngine(root.resolve("自动生成歌词").resolve("引擎"), ffmpeg = ffmpeg),
            afterSaved = { query, embedded, sidecar ->
                if (!closed) {
                    localTtmlLyrics.invalidate(query.path)
                    when (embedded) {
                        true -> coordinator?.savedLyrics(query)
                        false -> coordinator?.savedLyrics(query, requireNotNull(sidecar))
                        null -> coordinator?.restoredLocalLyrics(query)
                    }
                    java.awt.EventQueue.invokeLater {
                        workspace?.session?.manual?.localLyricsSaved(query.path)
                    }
                }
            },
            cachedDocument = { query -> cache.getLyrics(query)?.document },
        ).also { lyricGeneration = it }
        workspace = performance.measure(Operation.WORKSPACE) {
            LyricsWorkspace({ LyricsWorkspaceSession(manualOperations, metadataOperations, tutorialPreferences, batch, describeBatchFailure,
                timingTransport, calibration, SpwTimingAudioDecoder(ffmpeg, performance), uiState, generation) }, ::toastWarning, generation) {
                val selected = output.currentSelection()
                if (selected != null && !closed && runCatching { isCurrentPlaybackOutput(selected.query) }.getOrDefault(false)) {
                    selected.document?.sourceAttributionLinks().orEmpty()
                } else {
                    emptyList()
                }
            }
        }
        hostUi = performance.measure(Operation.HOST_START) {
            HostUiIntegration(
                checkNotNull(workspace), ::toastWarning, performance,
                HookPointCache.at(cacheDirectory.resolve("宿主Hook.properties")),
            ).also { it.start() }
        }
        val sharedLyricsState = CurrentLyricsState(
            current = { if (closed) null else runCatching { libraryTracks.current() }.getOrNull() },
            selection = { coordinator?.currentLyrics() },
            original = { query, embedded ->
                if (query.isExternalPlayback) externalPlayback.snapshot()?.takeIf {
                    it.identity == externalTrackIdentity(query)
                }?.let(::originalExternalLyrics)
                else localTtmlLyrics.original(query.path, embedded)
            },
            chorus = { query -> chorusCoordinator?.getCached(query) },
        )
        currentLyricsApi = CurrentLyricsBridge(
            state = sharedLyricsState,
            canOpenSearch = { !closed && workspace?.available == true },
            open = { _, stillCurrent -> java.awt.EventQueue.invokeLater {
                if (!closed && stillCurrent() && workspace?.available == true) {
                    workspace?.open(LyricsToolPage.SEARCH)
                }
            } },
            match = { query, stillCurrent ->
                if (!closed && stillCurrent()) {
                    runCatching { coordinator?.useAutomatic(query) }
                        .onSuccess { if (it == true) localApiService?.notifyStateChanged() }
                        .onFailure {
                            PluginLog.taskFailure("恢复自动匹配失败", it)
                            toastWarning(it.message ?: "恢复自动匹配失败。")
                        }
                }
            },
        ).also { it.start() }
        val apiAdapter = LocalApiAdapter(
            lyricsState = sharedLyricsState,
            externalPlayback = { if (closed) null else externalPlayback.snapshot() },
            hostPlaying = { WorkshopApi.playback.isPlaying() },
            hostClock = hostClock,
        ).also { localApiAdapter = it }
        localApiService = dev.gaboron.spwlyrics.localapi.LocalApiService(
            store = dev.gaboron.spwlyrics.localapi.LocalApiSettingsStore(
                dev.gaboron.spwlyrics.localapi.LocalApiSettingsStore.defaultPath(root),
            ),
            stateProvider = apiAdapter,
            initialEnabled = settings?.localApiEnabled() == true,
            persistEnabled = { enabled -> settings?.setLocalApiEnabled(enabled) },
            notify = ::toastWarning,
        ).also {
            dev.gaboron.spwlyrics.localapi.LocalApiSettings.activeService = it
            it.startIfEnabled()
        }
        cacheWorker.execute {
            if (!closed) runCatching {
                cache.purgeObsolete()
            }.onFailure { PluginLog.hostWarning("清理旧歌词缓存失败", it) }
        }
        scheduleCacheMaintenance(cache)
        maintenance.execute {
            if (!closed) runCatching {
                performance.measure(Operation.STORAGE_PREPARE) { cache.prepare() }
            }.onFailure {
                PluginLog.hostWarning("缓存目录准备失败，将在读写时重试", it)
            }
        }
        maintenance.scheduleWithFixedDelay({ if (!closed) performance.report("running") }, 60, 60, java.util.concurrent.TimeUnit.SECONDS)
        maintenance.scheduleWithFixedDelay({ if (!closed) logs.prune() }, 1, 1, java.util.concurrent.TimeUnit.HOURS)
        maintenance.scheduleWithFixedDelay({
            if (!closed) runCatching {
                val previous = externalTrack
                val next = externalPlayback.snapshotForOutput(previous?.sourceName?.canonicalName)
                externalTrack = next
                val selected = coordinator?.currentQuery()
                val sourceRevision = next?.let(externalPlayback::sourceLyrics)?.revision ?: -1L
                if (next != null && (next.identity != previous?.identity || output.currentSelection() == null ||
                    selected?.playbackSessionId != next.sessionId ||
                    selected.playbackTrackRevision != next.trackRevision || selected.playbackUri != next.uri ||
                    next.title != previous.title || next.artist != previous.artist || next.album != previous.album ||
                    next.durationMs != previous.durationMs || next.recordingIds != previous.recordingIds ||
                    sourceRevision != externalSourceRevision)) loadExternal(next)
                else if (next == null) {
                    if (previous != null) hostRestorePending = true
                    if (selected != null && !selected.isExternalPlayback) hostRestorePending = false
                    val now = System.nanoTime()
                    if (hostRestorePending && now >= hostRestoreAt) {
                        hostRestorePending = !runCatching { hostRefreshBridge.reloadCurrentLyrics() }.getOrDefault(false)
                        hostRestoreAt = now + 2_000_000_000L
                    }
                    // Native callbacks are primary. This recovers virtual tracks published only to host state.
                    val host = libraryTracks.current()
                    if (host != null && localMediaPath(host.path) == null && host != selected) {
                        val policy = settings?.automaticReplacementPolicy() ?: AutomaticReplacementPolicy.ALWAYS
                        val missing = runCatching { WorkshopApi.playback.getLyricsLines().isEmpty() }.getOrDefault(false)
                        val phase = if (policy == AutomaticReplacementPolicy.WHEN_LOCAL_MISSING && missing)
                            LyricsLoadPhase.AFTER_LOCAL_MISSING else LyricsLoadPhase.BEFORE_LOCAL
                        coordinator?.onLoad(host, phase, policy)
                        chorusCoordinator?.ensure(host, cache.getLyrics(host)?.candidate)
                    }
                }
                if (next != null) hostRestorePending = false
                externalSourceRevision = sourceRevision
            }
        }, 0, 500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun recoverCurrentLyrics() = startupRecovery?.start()

    fun beforeLoad(mediaItem: PlaybackExtensionPoint.MediaItem): String? = performance.measure(Operation.BEFORE_LOAD) {
        load(mediaItem, LyricsLoadPhase.BEFORE_LOCAL)
    }
    fun afterLocalLyricsMissing(mediaItem: PlaybackExtensionPoint.MediaItem): String? = performance.measure(Operation.AFTER_MISSING) {
        load(mediaItem, LyricsLoadPhase.AFTER_LOCAL_MISSING)
    }
    fun currentQuery(): TrackQuery? = runCatching { libraryTracks.current() }.getOrElse { error ->
        PluginLog.warning("读取当前歌曲失败", error)
        toastWarning(if (error is PluginPermissionDeniedException) {
            "请在 SPW 的插件权限中授予曲库读取权限。"
        } else {
            "读取当前歌曲失败：${error.message ?: "未知错误"}"
        })
        null
    }
    @Synchronized
    fun openManualSearch() {
        workspace?.open(LyricsToolPage.SEARCH)
    }
    @Synchronized
    fun openBatchProcessing() {
        workspace?.open(LyricsToolPage.BATCH)
    }
    @Synchronized
    fun openMetadataEditor() {
        workspace?.open(LyricsToolPage.METADATA)
    }
    fun openWorkspace() = workspace?.open(LyricsToolPage.BATCH)
    fun timingSeeked(position: Long = -1L) {
        timingPlayback?.seeked()
        if (position >= 0L) localApiAdapter?.onHostSeekTo(position)
        localApiService?.notifyStateChanged()
    }
    fun playbackStateChanged(state: PlaybackExtensionPoint.State) {
        localApiAdapter?.onHostStateChanged(state)
        localApiService?.notifyStateChanged()
    }
    fun playbackPlayingChanged(playing: Boolean) {
        localApiAdapter?.onHostPlayingChanged(playing)
        localApiService?.notifyStateChanged()
    }
    fun playbackPositionUpdated(position: Long) {
        localApiAdapter?.onHostPositionUpdated(position)
    }
    fun openCacheFolder() {
        if (cacheFolderOpener?.open() != true) toastWarning("无法打开缓存文件夹，请检查 ${root.resolve("cache")}")
    }
    fun exportLogs() {
        if (closed || !exporting.compareAndSet(false, true)) return
        logs.export().whenCompleteAsync({ path, failure ->
            try {
                if (closed) return@whenCompleteAsync
                if (failure != null) {
                    PluginLog.hostWarning("导出日志失败", failure)
                    toastWarning("日志导出失败，请检查 $root 的写入权限和剩余空间后重试。")
                } else {
                    val opened = CacheFolderOpener(path.parent).open()
                    val message = if (opened) "日志已导出：${path.fileName}" else "日志已保存到 $path"
                    runCatching { WorkshopApi.ui.toast(message, WorkshopApi.Ui.ToastType.Success) }
                }
            } finally {
                exporting.set(false)
            }
        }, maintenance)
    }

    private fun scheduleCacheMaintenance(cache: FileLyricsCache) {
        val pending = AtomicBoolean()
        // Precache refreshes the library every five minutes. Revisit unchanged files periodically
        // for expiry and playback handoff, without parsing the entire cache on every refresh.
        var previous: Map<String, TrackQuery>? = null
        var completedAt = 0L
        fun maintain() {
            val first = libraryTracks.snapshot()
            val byId = first.associateBy { it.trackId }
            if (byId.size == first.size && previous == byId &&
                System.nanoTime() - completedAt < java.util.concurrent.TimeUnit.HOURS.toNanos(1)
            ) return
            Thread.sleep(5_000)
            val second = libraryTracks.snapshot()
            if (!stableLibrary(first, second)) return
            cache.maintain(
                second,
                removed = { origin -> confirmedAbsent(origin, byId, libraryTracks::findForMaintenance) },
                protectedKeys = {
                    check(!closed)
                    libraryTracks.requirePermission()
                    setOfNotNull(libraryTracks.current()?.key, coordinator?.currentQuery()?.key)
                },
            )
            previous = byId
            completedAt = System.nanoTime()
        }

        fun request() {
            if (closed || !pending.compareAndSet(false, true)) return
            try {
                cacheWorker.schedule({
                    try {
                        maintain()
                    } catch (failure: Exception) {
                        if (!closed && failure !is PluginPermissionDeniedException)
                            PluginLog.hostWarning("跳过歌词缓存维护", failure)
                    } finally {
                        pending.set(false)
                    }
                }, 10, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // A batch library read can finish during session shutdown.
                pending.set(false)
            }
        }
        libraryTracks.onLibraryLoaded = ::request
        cacheWorker.scheduleWithFixedDelay(::request, 1, 360, java.util.concurrent.TimeUnit.MINUTES)
    }

    fun closeLogs() {
        PluginLog.info("停用 SPW Lyrics")
        PluginLog.detach()
        logs.close()
    }

    fun openSponsor() {
        runCatching(SponsorLink::open).onFailure {
            toastWarning("无法打开赞助页面，请手动访问：${SponsorLink.URL}")
        }
    }

    fun resetTutorials() {
        if (resetTutorialState?.invoke() == true) {
            workspace?.resetTutorials()
            toastWarning("已重置全部教程，进入手动搜索、元数据编辑或批量管理页即可从头查看。")
        } else toastWarning("教程重置未完成，请检查插件数据目录的写入权限后重试。")
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        startupRecovery?.close()
        startupRecovery = null
        cacheWorker.shutdownNow()
        maintenance.shutdownNow()
        val resources = listOfNotNull(localApiService, currentLyricsApi, hostUi, workspace, lyricGeneration, settings, batchProcessor, precache,
            chorusCoordinator, coordinator)
        if (dev.gaboron.spwlyrics.localapi.LocalApiSettings.activeService === localApiService) {
            dev.gaboron.spwlyrics.localapi.LocalApiSettings.activeService = null
        }
        localApiService = null
        localApiAdapter = null
        currentLyricsApi = null
        hostUi = null
        workspace = null
        lyricGeneration = null
        timingPlayback = null
        cacheFolderOpener = null
        resetTutorialState = null
        settings = null
        batchProcessor = null
        precache = null
        chorusCoordinator = null
        lyricsCache = null
        coordinator = null
        resources.forEach { resource ->
            runCatching { resource.close() }.onFailure {
                PluginLog.hostWarning("停用歌词模块失败：${resource.javaClass.simpleName}", it)
            }
        }
        libraryTracks.clear()
        externalOriginal = null
    }

    private fun load(
        mediaItem: PlaybackExtensionPoint.MediaItem,
        phase: LyricsLoadPhase,
    ): String? {
        if (closed) return null
        if (externalPlayback.snapshot() != null) return null
        val query = libraryTracks.fromLyricsCallback(mediaItem)
        val result = coordinator?.onLoad(
            query,
            phase,
            settings?.automaticReplacementPolicy() ?: AutomaticReplacementPolicy.ALWAYS,
            localEmbedded = { localTtmlLyrics.loadEmbedded(mediaItem.path) },
            localSidecar = { extension -> localTtmlLyrics.loadSavedSidecar(mediaItem.path, extension) },
        )
        if (phase == LyricsLoadPhase.BEFORE_LOCAL) {
            if (result == null) localTtmlLyrics.observeOriginal(query.path)
            startupRecovery?.beforeLoadCompleted(query)
        }
        precache?.trackChanged(query)
        chorusCoordinator?.ensure(query, lyricsCache?.getLyrics(query)?.candidate)
        localApiService?.notifyStateChanged()
        return result
    }

    private fun loadExternal(track: ExternalPlayback) {
        if (closed || externalPlayback.snapshot()?.identity != track.identity) return
        val query = track.toQuery()
        val policy = settings?.automaticReplacementPolicy() ?: AutomaticReplacementPolicy.ALWAYS
        val original = originalExternalLyrics(track)
        coordinator?.onLoad(query, LyricsLoadPhase.BEFORE_LOCAL, policy,
            externalOriginal = if (policy == AutomaticReplacementPolicy.ALWAYS) null else ({ original }),
            localEmbedded = { original })
        if (policy == AutomaticReplacementPolicy.WHEN_LOCAL_MISSING && original == null)
            coordinator?.onLoad(query, LyricsLoadPhase.AFTER_LOCAL_MISSING, policy)
        chorusCoordinator?.ensure(query, lyricsCache?.getLyrics(query)?.candidate)
        localApiService?.notifyStateChanged()
    }

    private fun ExternalLyrics.document(): LyricsDocument? = runCatching {
        if (content.length > 2_000_000 || spl.length > 2_000_000) return null
        val document = when (format) {
            "empty" -> LyricsDocument(LyricsSource.LOCAL, LyricsFormat.PLAIN, emptyList())
            "ttml" -> TtmlCodec().parse(content, LyricsSource.LOCAL)
            "lrc" -> MetadataTimedLyricsReader.parse(spl.ifBlank { content }, mergeSameTimeRows = spl.isNotBlank())
            else -> return null
        }
        document.copy(metadata = document.metadata +
            (EXTERNAL_SOURCE_OFFSET to listOf(offsetMs.coerceIn(-600_000, 600_000).toString())))
    }.getOrNull()

    private fun originalExternalLyrics(track: ExternalPlayback): LyricsDocument? {
        val source = externalPlayback.sourceLyrics(track)
        val revision = source?.revision ?: -1L
        externalOriginal?.takeIf { it.identity == track.identity && it.revision == revision }?.let { return it.document }
        return source?.document().also { externalOriginal = ExternalOriginal(track.identity, revision, it) }
    }

    private fun ExternalPlayback.toQuery() = TrackQuery(title, TrackQuery.splitArtists(artist), album,
        durationMs = durationMs.takeIf { it > 0 }, trackId = uri, externalIds = recordingIds,
        playbackProvider = provider, playbackUri = uri, playbackSessionId = sessionId, playbackTrackRevision = trackRevision,
        playbackObjectName = sourceName.canonicalName)

    private fun isCurrentTrack(query: TrackQuery): Boolean = currentQuery()?.let {
        if (query.isExternalPlayback) it == query else it.key == query.key
    } == true

    private fun isCurrentPlaybackOutput(query: TrackQuery): Boolean {
        val external = externalPlayback.snapshotForOutput(query.playbackObjectName)
        if (query.isExternalPlayback) return external?.matches(query) == true
        return external == null && WorkshopApi.playback.getCurrentMediaItem()?.let { item ->
            item.path == query.path && (query.trackId.isBlank() || item.id.isBlank() || query.trackId == item.id)
        } == true
    }

    private fun externalTrackIdentity(query: TrackQuery): String = listOf(query.playbackObjectName, query.playbackProvider,
        query.playbackSessionId, query.playbackTrackRevision.toString(), query.playbackUri).joinToString("") { "${it.length}:$it" }

    private fun toastWarning(message: String) {
        if (closed) return
        runCatching { WorkshopApi.ui.toast(message, WorkshopApi.Ui.ToastType.Warning) }
    }
}

internal const val EXTERNAL_SOURCE_OFFSET = "spw.externalSourceOffsetMs"
