@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.lyrics.timing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 工作台 UI 控制器与状态投影层（Stage 3 完整协调器）。
 * 严格遵循锁分离原则：所有扫描、批量推理、数据库查询与磁盘落盘均在后台线程执行，锁外派发快照。
 */
internal class TimingUiController(
    private val scanner: LibraryLyricsScanner = LibraryLyricsScanner(),
    private val backupService: LyricsBackupService = LyricsBackupService(),
    private val workerClient: AlignmentWorkerClient = AlignmentWorkerClient(),
    private val workerManager: AlignmentWorkerManager = AlignmentWorkerManager(workerClient = workerClient),
    private val saveService: LyricsSaveService = LyricsSaveService(backupService = backupService)
) {
    private val scannerExecutor: ExecutorService = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "spw-lt-scanner-${scannerThreadIdx.incrementAndGet()}").apply { isDaemon = true }
    }
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "spw-lt-io").apply { isDaemon = true }
    }

    private val stateLock = Any()
    private var disposed = false
    private var activeScanCancel: AtomicBoolean? = null
    private val lastPlaybackFlushMs = AtomicLong(0L)
    private val lastScanRefreshMs = AtomicLong(0L)
    private val lastPreviewPosUpdateMs = AtomicLong(0L)
    private val lastObservedPosUpdateMs = AtomicLong(0L)
    private val lastObservedHostPosMs = AtomicLong(0L)
    private val previewStartedAtMs = AtomicLong(0L)
    private val modelPollRunning = AtomicBoolean(false)
    @Volatile
    private var hostPrefWriter: ((String, Any) -> Unit)? = null

    private val batchCoordinator: BatchAlignmentCoordinator = BatchAlignmentCoordinator(
        scanner = scanner,
        workerClient = workerClient,
        saveService = saveService,
        backupService = backupService,
        onSnapshotChanged = { snap ->
            if (!isDisposed()) {
                Snapshot.withMutableSnapshot { batchState = snap }
            }
        },
        onToast = { message, success ->
            if (!isDisposed()) {
                Snapshot.withMutableSnapshot { statusBanner = message }
                optionalHostCall("显示通知失败") {
                    WorkshopApi.ui.toast(
                        message,
                        if (success) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning
                    )
                }
            }
        },
        onTrackSaved = {
            if (!isDisposed()) {
                val now = System.currentTimeMillis()
                val prev = lastScanRefreshMs.get()
                if (now - prev >= 2_000L && lastScanRefreshMs.compareAndSet(prev, now)) {
                    startScan(forceRefresh = false)
                }
                refreshEngineAndBackups()
            }
        }
    )

    var isOpen by mutableStateOf(false)
        private set
    var openTriggerSeq by mutableIntStateOf(0)
        private set
    var activeTab by mutableStateOf(WorkbenchTab.QUEUE)
        private set

    var showSidebarEntry by mutableStateOf(true)
        private set
    var reduceMotion by mutableStateOf(false)
        private set
    var exportFormatOption by mutableStateOf(ExportFormatOption.IN_PLACE)
        private set
    var alignmentSettings by mutableStateOf(AlignmentSettings())
        private set

    var workerHealth by mutableStateOf(WorkerHealth(online = false, message = "引擎未启动"))
        private set
    var isStartingWorker by mutableStateOf(false)
        private set
    var workerStartHint by mutableStateOf("")
        private set

    var isScanning by mutableStateOf(false)
        private set
    var scanProgress by mutableIntStateOf(0)
        private set
    var scanTotal by mutableIntStateOf(0)
        private set
    var scanDurationMs by mutableLongStateOf(0L)
        private set
    var scanCacheHits by mutableIntStateOf(0)
        private set

    var retrievalOrder by mutableStateOf(listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED))
        private set
    var results by mutableStateOf<List<TrackLyricsScanResult>>(emptyList())
        private set

    // 4 种扫描范围筛选
    var scanScope by mutableStateOf(ScanScopeType.ALL_LIBRARY)
        private set
    var hostPlaylists by mutableStateOf<List<HostPlaylistOption>>(emptyList())
        private set
    var selectedPlaylistId by mutableStateOf<String?>(null)
        private set
    var selectedFolderPrefix by mutableStateOf<String?>(null)
        private set
    var scopedTrackKeys by mutableStateOf<Set<String>?>(null)
        private set

    var selectedCategoryFilter by mutableStateOf<LyricsCategory?>(null)
        private set
    var selectedOriginFilter by mutableStateOf<LyricsOrigin?>(null)
        private set
    var searchQuery by mutableStateOf("")
        private set
    var selectedTrackKey by mutableStateOf<String?>(null)
        private set
    var selectedBatchKeys by mutableStateOf<Set<String>>(emptySet())
        private set

    var batchState by mutableStateOf(BatchCoordinatorSnapshot())
        private set
    var reviewBucketFilter by mutableStateOf<ConfidenceBucket?>(null)
        private set
    var activePreviewTrackKey by mutableStateOf<String?>(null)
        private set
    var activePreviewDraft by mutableStateOf<StoredDraft?>(null)
        private set
    var previewPositionMs by mutableLongStateOf(0L)
        private set
    var previewIsPlaying by mutableStateOf(false)
        private set
    var previewHostInjected by mutableStateOf(false)
        private set
    var backupBatches by mutableStateOf<List<BackupBatchSummary>>(emptyList())
        private set
    var backedUpTracks by mutableStateOf<List<BackedUpTrackSummary>>(emptyList())
        private set
    var companionStatus by mutableStateOf(CompanionStatus())
        private set

    var showModelManagerDialog by mutableStateOf(false)
        private set
    var modelCatalog by mutableStateOf<ModelCatalogSnapshot?>(null)
        private set
    var isLoadingModelCatalog by mutableStateOf(false)
        private set
    var standaloneModelDownload by mutableStateOf(ModelDownloadStatus())
        private set

    var statusBanner by mutableStateOf<String?>(null)
        private set

    fun setHostPreferenceWriter(writer: (String, Any) -> Unit) {
        hostPrefWriter = writer
    }

    fun initPersistedStateAsync() {
        ioExecutor.execute {
            if (!isDisposed()) {
                batchCoordinator.initFromDisk()
            }
        }
    }

    fun updateHostPreferences(
        showSidebar: Boolean,
        reduceMotionPref: Boolean,
        exportFormat: ExportFormatOption = exportFormatOption,
        alignment: AlignmentSettings = alignmentSettings,
        autoSaveHighConf: Boolean = batchState.autoSaveHighConfidence
    ) {
        Snapshot.withMutableSnapshot {
            showSidebarEntry = showSidebar
            reduceMotion = reduceMotionPref
            exportFormatOption = exportFormat
            alignmentSettings = alignment
        }
        batchCoordinator.setAutoSaveHighConfidence(autoSaveHighConf, persist = false)
    }

    fun open() {
        val shouldAutoScan: Boolean
        synchronized(stateLock) {
            if (disposed) return
            shouldAutoScan = results.isEmpty() && !isScanning
        }
        Snapshot.withMutableSnapshot {
            isOpen = true
            openTriggerSeq++
        }
        ioExecutor.execute {
            if (isDisposed()) return@execute
            batchCoordinator.initFromDisk()
            val playlists = SpwHostScopeBridge.listNativePlaylists()
            val backups = backupService.listBatches()
            val trackBackups = backupService.listBackedUpTracks()
            val companion = SpwLyricsCompanionBridge.probeStatus()
            Snapshot.withMutableSnapshot {
                hostPlaylists = playlists
                if (selectedPlaylistId == null && playlists.isNotEmpty()) {
                    selectedPlaylistId = playlists.first().id
                }
                backupBatches = backups
                backedUpTracks = trackBackups
                companionStatus = companion
            }
        }
        ensureWorkerReadyAsync(reportFailure = false)
        if (shouldAutoScan) {
            startScan(forceRefresh = false)
        }
    }

    fun close() {
        Snapshot.withMutableSnapshot { isOpen = false }
    }

    fun selectTab(tab: WorkbenchTab) {
        Snapshot.withMutableSnapshot { activeTab = tab }
        if (tab == WorkbenchTab.ENGINE) {
            refreshEngineAndBackups()
        }
    }

    fun refreshEngineAndBackups() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val backups = backupService.listBatches()
            val trackBackups = backupService.listBackedUpTracks()
            val companion = SpwLyricsCompanionBridge.probeStatus()
            val health = workerClient.checkHealth()
            val catalog = if (health.online) workerClient.fetchModelCatalog().getOrNull() else null
            Snapshot.withMutableSnapshot {
                backupBatches = backups
                backedUpTracks = trackBackups
                companionStatus = companion
                workerHealth = health
                if (catalog != null) {
                    modelCatalog = catalog
                    standaloneModelDownload = catalog.modelDownload
                }
            }
            if (catalog?.modelDownload?.active == true) {
                startModelDownloadPoller()
            }
        }
    }

    fun openModelManagerDialog() {
        Snapshot.withMutableSnapshot {
            showModelManagerDialog = true
            isLoadingModelCatalog = true
        }
        refreshModelCatalogAsync(ensureStarted = true)
    }

    fun closeModelManagerDialog() {
        Snapshot.withMutableSnapshot { showModelManagerDialog = false }
    }

    fun refreshModelCatalogAsync(ensureStarted: Boolean = false) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            Snapshot.withMutableSnapshot { isLoadingModelCatalog = true }
            try {
                var health = workerClient.checkHealth()
                if (!health.online && ensureStarted) {
                    health = ensureWorkerReadyBlocking { }.getOrElse {
                        Snapshot.withMutableSnapshot {
                            statusBanner = "无法唤醒本地引擎，无法拉取模型列表：${it.message}"
                        }
                        return@execute
                    }
                }
                val catalog = workerClient.fetchModelCatalog().getOrElse { err ->
                    Snapshot.withMutableSnapshot { statusBanner = err.message }
                    return@execute
                }
                Snapshot.withMutableSnapshot {
                    workerHealth = health
                    modelCatalog = catalog
                    standaloneModelDownload = catalog.modelDownload
                }
                if (catalog.modelDownload.active) {
                    startModelDownloadPoller()
                }
            } finally {
                Snapshot.withMutableSnapshot { isLoadingModelCatalog = false }
            }
        }
    }

    fun downloadModelAsync(modelId: String, autoSelectAlign: Boolean = false) {
        if (isDisposed() || standaloneModelDownload.active) return
        if (autoSelectAlign) {
            setModelVariant(modelId)
        }
        val existingItem = modelCatalog?.items?.firstOrNull { it.id == modelId }
        val initialLabel = existingItem?.name ?: modelId
        Snapshot.withMutableSnapshot {
            standaloneModelDownload = ModelDownloadStatus(
                active = true,
                modelId = modelId,
                label = initialLabel,
                percent = 0
            )
        }
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val health = workerClient.checkHealth()
            if (!health.online) {
                val started = ensureWorkerReadyBlocking { }
                if (started.isFailure) {
                    val msg = "启动本地引擎失败：${started.exceptionOrNull()?.message}"
                    Snapshot.withMutableSnapshot {
                        standaloneModelDownload = ModelDownloadStatus(
                            active = false,
                            modelId = modelId,
                            label = initialLabel,
                            error = msg
                        )
                        statusBanner = msg
                    }
                    return@execute
                }
            }
            val res = workerClient.startModelDownload(modelId)
            res.fold(
                onSuccess = {
                    startModelDownloadPoller(graceDeadlineMs = System.currentTimeMillis() + 2_500L)
                },
                onFailure = { err ->
                    val msg = "启动模型下载失败：${err.message}"
                    Snapshot.withMutableSnapshot {
                        standaloneModelDownload = ModelDownloadStatus(
                            active = false,
                            modelId = modelId,
                            label = initialLabel,
                            error = msg
                        )
                        statusBanner = msg
                    }
                }
            )
        }
    }

    fun cancelModelDownloadAsync() {
        val currentId = standaloneModelDownload.modelId
        val currentLabel = standaloneModelDownload.label
        Snapshot.withMutableSnapshot {
            standaloneModelDownload = ModelDownloadStatus(
                active = false,
                modelId = currentId,
                label = currentLabel,
                error = "已取消下载"
            )
            statusBanner = "正在停止模型下载..."
        }
        Thread({
            if (isDisposed()) return@Thread
            workerClient.cancelModelDownload()
            workerClient.checkHealth().let { h ->
                if (!isDisposed()) {
                    Snapshot.withMutableSnapshot {
                        workerHealth = h
                        standaloneModelDownload = h.modelDownload
                        statusBanner = if (!h.modelDownload.active) "已取消模型下载" else statusBanner
                    }
                }
            }
        }, "spw-lt-dl-cancel").apply { isDaemon = true }.start()
    }

    fun openModelsDirectory() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            runCatching {
                val modelsDir = TimingLog.dataDir().resolve("models")
                java.nio.file.Files.createDirectories(modelsDir)
                val os = System.getProperty("os.name").orEmpty().lowercase()
                if (os.contains("win")) {
                    ProcessBuilder("explorer.exe", modelsDir.toAbsolutePath().toString()).start()
                } else {
                    java.awt.Desktop.getDesktop().open(modelsDir.toFile())
                }
            }.onFailure { err ->
                TimingLog.warn("打开模型目录失败", err)
                Snapshot.withMutableSnapshot {
                    statusBanner = "打开模型目录失败：${err.message}"
                }
            }
        }
    }

    fun setModelVariant(variantId: String) {
        val clean = variantId.trim().lowercase().ifBlank { "auto" }
        Snapshot.withMutableSnapshot {
            alignmentSettings = alignmentSettings.copy(modelVariant = clean)
        }
        ioExecutor.execute {
            if (!isDisposed()) {
                hostPrefWriter?.invoke("align.model_variant", clean)
            }
        }
    }

    private fun startModelDownloadPoller(graceDeadlineMs: Long = 0L) {
        if (!modelPollRunning.compareAndSet(false, true)) return
        Thread({
            var sawActive = false
            try {
                while (!isDisposed()) {
                    val health = workerClient.checkHealth()
                    val dl = health.modelDownload
                    if (dl.active) {
                        sawActive = true
                        Snapshot.withMutableSnapshot {
                            workerHealth = health
                            standaloneModelDownload = dl
                        }
                    } else if (!sawActive && dl.error.isNullOrBlank() && System.currentTimeMillis() < graceDeadlineMs) {
                        Snapshot.withMutableSnapshot {
                            workerHealth = health
                        }
                        Thread.sleep(300L)
                        continue
                    } else {
                        Snapshot.withMutableSnapshot {
                            workerHealth = health
                            standaloneModelDownload = dl
                        }
                        val catalog = workerClient.fetchModelCatalog().getOrNull()
                        Snapshot.withMutableSnapshot {
                            if (catalog != null) modelCatalog = catalog
                            if (!dl.error.isNullOrBlank()) {
                                statusBanner = "模型下载未完成：${dl.error}"
                            } else if (showModelManagerDialog) {
                                statusBanner = "模型文件已更新"
                            }
                        }
                        break
                    }
                    Thread.sleep(400L)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                modelPollRunning.set(false)
            }
        }, "spw-lt-dl-poll").apply { isDaemon = true }.start()
    }

    fun ensureWorkerReadyAsync(reportFailure: Boolean = true) {
        if (isDisposed() || isStartingWorker) return
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val current = workerClient.checkHealth()
            if (current.online) {
                val catalog = if (modelCatalog == null) workerClient.fetchModelCatalog().getOrNull() else null
                Snapshot.withMutableSnapshot {
                    workerHealth = current
                    if (catalog != null) {
                        modelCatalog = catalog
                        standaloneModelDownload = catalog.modelDownload
                    }
                    isStartingWorker = false
                    workerStartHint = ""
                }
                return@execute
            }

            Snapshot.withMutableSnapshot {
                isStartingWorker = true
                workerStartHint = "正在唤醒本地对齐引擎..."
            }
            try {
                val res = workerManager.ensureRunning { hint ->
                    if (!isDisposed()) {
                        Snapshot.withMutableSnapshot { workerStartHint = hint }
                    }
                }
                val catalog = if (res.isSuccess) workerClient.fetchModelCatalog().getOrNull() else null
                res.fold(
                    onSuccess = { health ->
                        Snapshot.withMutableSnapshot {
                            workerHealth = health
                            if (catalog != null) {
                                modelCatalog = catalog
                                standaloneModelDownload = catalog.modelDownload
                            }
                        }
                    },
                    onFailure = { err ->
                        TimingLog.warn("自动启动本地对齐引擎失败", err)
                        Snapshot.withMutableSnapshot {
                            workerHealth = WorkerHealth(online = false, message = "引擎启动失败")
                            if (reportFailure) {
                                statusBanner = "本地对齐引擎启动失败：${err.message}"
                            }
                        }
                    }
                )
            } finally {
                Snapshot.withMutableSnapshot {
                    isStartingWorker = false
                    workerStartHint = ""
                }
            }
        }
    }

    fun restartWorkerAsync() {
        if (isDisposed() || batchState.isRunning || isStartingWorker) return
        ioExecutor.execute {
            if (isDisposed()) return@execute
            Snapshot.withMutableSnapshot {
                isStartingWorker = true
                workerStartHint = "正在停止并重启本地对齐引擎..."
            }
            try {
                workerManager.stopAnyRunningWorker()
                val res = workerManager.ensureRunning { hint ->
                    if (!isDisposed()) {
                        Snapshot.withMutableSnapshot { workerStartHint = hint }
                    }
                }
                val catalog = if (res.isSuccess) workerClient.fetchModelCatalog().getOrNull() else null
                res.fold(
                    onSuccess = { health ->
                        Snapshot.withMutableSnapshot {
                            workerHealth = health
                            if (catalog != null) {
                                modelCatalog = catalog
                                standaloneModelDownload = catalog.modelDownload
                            }
                            statusBanner = "本地对齐引擎已重启（${health.device}）"
                        }
                    },
                    onFailure = { err ->
                        Snapshot.withMutableSnapshot {
                            workerHealth = WorkerHealth(online = false, message = "重启失败")
                            statusBanner = "重启引擎失败：${err.message}"
                        }
                    }
                )
            } finally {
                Snapshot.withMutableSnapshot {
                    isStartingWorker = false
                    workerStartHint = ""
                }
            }
        }
    }

    fun selectScanScope(scope: ScanScopeType) {
        Snapshot.withMutableSnapshot {
            scanScope = scope
            if (scope == ScanScopeType.ALL_LIBRARY || scope == ScanScopeType.FOLDER) {
                scopedTrackKeys = null
            }
        }
        when (scope) {
            ScanScopeType.PLAYLIST -> {
                val pid = selectedPlaylistId ?: hostPlaylists.firstOrNull()?.id
                if (pid != null) selectPlaylist(pid) else refreshPlaylists()
            }
            ScanScopeType.CURRENT_QUEUE -> {
                ioExecutor.execute {
                    if (isDisposed()) return@execute
                    val keys = SpwHostScopeBridge.readCurrentQueueTrackKeys().toSet()
                    Snapshot.withMutableSnapshot { scopedTrackKeys = keys }
                }
            }
            else -> Unit
        }
    }

    fun refreshPlaylists() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val playlists = SpwHostScopeBridge.listNativePlaylists()
            val selectedId = selectedPlaylistId ?: playlists.firstOrNull()?.id
            val keys = selectedId?.let { SpwHostScopeBridge.readNativePlaylistTrackKeys(it) }
            Snapshot.withMutableSnapshot {
                hostPlaylists = playlists
                selectedPlaylistId = selectedId
                if (scanScope == ScanScopeType.PLAYLIST) {
                    scopedTrackKeys = keys
                }
            }
        }
    }

    fun selectPlaylist(playlistId: String) {
        Snapshot.withMutableSnapshot {
            selectedPlaylistId = playlistId
            scanScope = ScanScopeType.PLAYLIST
        }
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val keys = SpwHostScopeBridge.readNativePlaylistTrackKeys(playlistId)
            Snapshot.withMutableSnapshot { scopedTrackKeys = keys }
        }
    }

    fun selectFolder(folderPrefix: String?) {
        Snapshot.withMutableSnapshot {
            selectedFolderPrefix = folderPrefix
            scanScope = ScanScopeType.FOLDER
        }
    }

    fun updateCategoryFilter(category: LyricsCategory?) {
        Snapshot.withMutableSnapshot { selectedCategoryFilter = category }
    }

    fun updateOriginFilter(origin: LyricsOrigin?) {
        Snapshot.withMutableSnapshot { selectedOriginFilter = origin }
    }

    fun updateSearchQuery(query: String) {
        Snapshot.withMutableSnapshot { searchQuery = query }
    }

    fun selectTrack(trackResult: TrackLyricsScanResult?) {
        val key = trackResult?.let { PathRules.normalizePathKey(it.track.rawPath) }
        Snapshot.withMutableSnapshot { selectedTrackKey = key }
    }

    fun toggleBatchTrackSelection(trackResult: TrackLyricsScanResult) {
        val key = PathRules.normalizePathKey(trackResult.track.rawPath)
        val selectable = trackResult.isLocalWritable &&
            (trackResult.effectiveCategory == LyricsCategory.LINE_SYNCED ||
                trackResult.effectiveCategory == LyricsCategory.WORD_SYNCED)
        Snapshot.withMutableSnapshot {
            selectedTrackKey = key
            if (selectable) {
                selectedBatchKeys = if (key in selectedBatchKeys) selectedBatchKeys - key else selectedBatchKeys + key
            }
        }
    }

    fun selectAllVisibleLineSynced(visibleTracks: List<TrackLyricsScanResult>) {
        val keys = visibleTracks
            .filter { it.isLocalWritable && it.effectiveCategory == LyricsCategory.LINE_SYNCED }
            .mapTo(LinkedHashSet()) { PathRules.normalizePathKey(it.track.rawPath) }
        Snapshot.withMutableSnapshot { selectedBatchKeys = keys }
    }

    fun clearBatchSelection() {
        Snapshot.withMutableSnapshot { selectedBatchKeys = emptySet() }
    }

    fun updateReviewBucketFilter(bucket: ConfidenceBucket?) {
        Snapshot.withMutableSnapshot { reviewBucketFilter = bucket }
    }

    fun dismissStatusBanner() {
        Snapshot.withMutableSnapshot { statusBanner = null }
    }

    fun setAutoSaveHighConfidence(enabled: Boolean) {
        batchCoordinator.setAutoSaveHighConfidence(enabled, persist = true)
        ioExecutor.execute {
            if (!isDisposed()) {
                hostPrefWriter?.invoke("batch.auto_save_high_confidence", enabled)
            }
        }
    }

    fun toggleAutoSaveHighConfidence() = setAutoSaveHighConfidence(!batchState.autoSaveHighConfidence)

    fun setVocalSeparation(enabled: Boolean) {
        Snapshot.withMutableSnapshot {
            alignmentSettings = alignmentSettings.copy(vocalSeparation = enabled)
        }
        ioExecutor.execute {
            if (!isDisposed()) {
                hostPrefWriter?.invoke("align.vocal_separation", enabled)
            }
        }
    }

    fun setGlobalOffset(enabled: Boolean) {
        Snapshot.withMutableSnapshot {
            alignmentSettings = alignmentSettings.copy(globalOffset = enabled)
        }
        ioExecutor.execute {
            if (!isDisposed()) {
                hostPrefWriter?.invoke("align.global_offset", enabled)
            }
        }
    }

    fun startBatchAlignment(tracksToAlign: List<TrackLyricsScanResult>) {
        val writable = tracksToAlign.filter {
            it.isLocalWritable &&
                (it.effectiveCategory == LyricsCategory.LINE_SYNCED ||
                    it.effectiveCategory == LyricsCategory.WORD_SYNCED)
        }
        if (writable.isEmpty()) {
            Snapshot.withMutableSnapshot { statusBanner = "请先勾选至少一首包含时间轴的本地曲目" }
            return
        }
        Snapshot.withMutableSnapshot {
            selectedBatchKeys = emptySet()
            statusBanner = "已启动 AI 批量打轴（共 ${writable.size} 首），可在「质检与保存」页实时查看进度与试听"
        }
        batchCoordinator.startBatch(
            tracks = writable,
            settingsProvider = { alignmentSettings },
            exportOptionProvider = { exportFormatOption },
            retrievalOrderProvider = { retrievalOrder },
            ensureWorkerReady = ::ensureWorkerReadyBlocking
        )
    }

    fun pauseBatch() = batchCoordinator.pause()

    fun resumeBatch() {
        batchCoordinator.resume(
            settingsProvider = { alignmentSettings },
            exportOptionProvider = { exportFormatOption },
            retrievalOrderProvider = { retrievalOrder },
            ensureWorkerReady = ::ensureWorkerReadyBlocking
        )
    }

    fun cancelBatch() = batchCoordinator.cancelAll()

    fun clearBatch() {
        if (activePreviewTrackKey != null) {
            PlaybackBridgeRegistry.clearPreview()
            Snapshot.withMutableSnapshot {
                activePreviewTrackKey = null
                activePreviewDraft = null
                previewPositionMs = 0L
                previewIsPlaying = false
                previewHostInjected = false
            }
            ioExecutor.execute { SpwLyricsReloadBridge.reloadCurrentTrack() }
        }
        batchCoordinator.clearAll()
    }

    fun retryBatchItem(trackKey: String) {
        batchCoordinator.retryItem(
            trackKey = trackKey,
            settingsProvider = { alignmentSettings },
            exportOptionProvider = { exportFormatOption },
            retrievalOrderProvider = { retrievalOrder },
            ensureWorkerReady = ::ensureWorkerReadyBlocking
        )
    }

    fun togglePreviewDraft(trackKey: String) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            if (activePreviewTrackKey == trackKey) {
                val draft = batchCoordinator.loadDraft(trackKey)
                PlaybackBridgeRegistry.clearPreview()
                clearPreviewLocalState()
                val reload = draft?.let { SpwLyricsReloadBridge.reloadIfCurrentlyPlaying(Path.of(it.audioPath)) }
                Snapshot.withMutableSnapshot {
                    statusBanner = "已退出草稿试听" + (reload?.let { " · ${it.message}" } ?: "")
                }
                return@execute
            }

            val draft = batchCoordinator.loadDraft(trackKey)
            if (draft == null) {
                Snapshot.withMutableSnapshot { statusBanner = "未找到该曲目的草稿数据，无法预览" }
                return@execute
            }
            val shifted = shiftDocumentTimestamps(draft.document, draft.userOffsetMs)
            val spl = LyricsFormatters.toSpl(shifted)
            val audioPath = Path.of(draft.audioPath)
            val wasAlreadyPlayingThisTrack = SpwLyricsReloadBridge.isCurrentlyPlayingTrack(audioPath)
            previewStartedAtMs.set(System.currentTimeMillis())
            PlaybackBridgeRegistry.setPreview(audioPath, spl)
            val trackId = batchState.items.firstOrNull { it.trackKey == trackKey }?.trackId.orEmpty()
            val startOutcome = SpwLyricsReloadBridge.startOrReloadPreviewPlayback(
                trackId = trackId,
                title = draft.title,
                artist = draft.artist,
                audioPath = audioPath
            )
            val playingNow = runCatching { WorkshopApi.playback.isPlaying() }.getOrDefault(startOutcome.startedPlayback)
            val initialPosMs = if (wasAlreadyPlayingThisTrack && !startOutcome.switchedTrack) {
                lastObservedHostPosMs.get().coerceAtLeast(0L)
            } else {
                0L
            }
            Snapshot.withMutableSnapshot {
                activePreviewTrackKey = trackKey
                activePreviewDraft = draft
                previewPositionMs = initialPosMs
                previewIsPlaying = playingNow
                previewHostInjected = PlaybackBridgeRegistry.hostPreviewInjected
                statusBanner = if (startOutcome.startedPlayback) {
                    "正在实时试听《${draft.title}》草稿（未写盘，偏移 ${draft.userOffsetMs}ms · ${startOutcome.message}）"
                } else {
                    "已加载《${draft.title}》试听草稿，${startOutcome.message}"
                }
            }
            // 等待异步切歌与歌词加载完成后同步原生注入及播放状态
            Thread({
                runCatching { Thread.sleep(450L) }
                if (!isDisposed() && activePreviewTrackKey == trackKey) {
                    val playingLater = runCatching { WorkshopApi.playback.isPlaying() }.getOrDefault(previewIsPlaying)
                    val injected = PlaybackBridgeRegistry.hostPreviewInjected
                    Snapshot.withMutableSnapshot {
                        if (activePreviewTrackKey == trackKey) {
                            previewIsPlaying = playingLater
                            previewHostInjected = injected
                        }
                    }
                }
            }, "spw-lt-preview-sync").apply { isDaemon = true }.start()
        }
    }

    fun seekPreviewTo(positionMs: Long) {
        val safePos = positionMs.coerceAtLeast(0L)
        val draft = activePreviewDraft
        Snapshot.withMutableSnapshot {
            previewPositionMs = safePos
            previewIsPlaying = true
        }
        ioExecutor.execute {
            if (isDisposed()) return@execute
            if (draft != null) {
                val audioPath = Path.of(draft.audioPath)
                if (!SpwLyricsReloadBridge.isCurrentlyPlayingTrack(audioPath)) {
                    previewStartedAtMs.set(System.currentTimeMillis())
                    val trackId = batchState.items.firstOrNull { it.trackKey == draft.trackKey }?.trackId.orEmpty()
                    SpwLyricsReloadBridge.startOrReloadPreviewPlayback(
                        trackId = trackId,
                        title = draft.title,
                        artist = draft.artist,
                        audioPath = audioPath
                    )
                    runCatching { Thread.sleep(150L) }
                }
            }
            SpwLyricsReloadBridge.seekTo(safePos)
        }
    }

    fun togglePreviewPlayPause() {
        val draft = activePreviewDraft
        ioExecutor.execute {
            if (isDisposed()) return@execute
            if (draft != null) {
                val audioPath = Path.of(draft.audioPath)
                if (!SpwLyricsReloadBridge.isCurrentlyPlayingTrack(audioPath)) {
                    previewStartedAtMs.set(System.currentTimeMillis())
                    val trackId = batchState.items.firstOrNull { it.trackKey == draft.trackKey }?.trackId.orEmpty()
                    val res = SpwLyricsReloadBridge.startOrReloadPreviewPlayback(
                        trackId = trackId,
                        title = draft.title,
                        artist = draft.artist,
                        audioPath = audioPath
                    )
                    Snapshot.withMutableSnapshot { previewIsPlaying = res.startedPlayback }
                    return@execute
                }
            }
            val nowPlaying = SpwLyricsReloadBridge.togglePlayPause()
            Snapshot.withMutableSnapshot { previewIsPlaying = nowPlaying }
        }
    }

    fun onHostPositionUpdated(positionMs: Long) {
        if (isDisposed()) return
        val now = System.currentTimeMillis()
        if (activePreviewTrackKey == null) {
            val prevIdle = lastObservedPosUpdateMs.get()
            if (now - prevIdle >= 200L && lastObservedPosUpdateMs.compareAndSet(prevIdle, now)) {
                lastObservedHostPosMs.set(positionMs.coerceAtLeast(0L))
            }
            return
        }
        val prev = lastPreviewPosUpdateMs.get()
        if (now - prev < 40L || !lastPreviewPosUpdateMs.compareAndSet(prev, now)) return
        val currentPath = runCatching { WorkshopApi.playback.getCurrentMediaItem()?.path }.getOrNull()
        if (!currentPath.isNullOrBlank() && !PlaybackBridgeRegistry.isPreviewingTrackPath(currentPath)) {
            if (now - previewStartedAtMs.get() > 1_800L) {
                PlaybackBridgeRegistry.clearPreview()
                clearPreviewLocalState()
            }
            return
        }
        lastObservedHostPosMs.set(positionMs.coerceAtLeast(0L))
        val injected = PlaybackBridgeRegistry.hostPreviewInjected
        Snapshot.withMutableSnapshot {
            if (activePreviewTrackKey != null) {
                previewPositionMs = positionMs.coerceAtLeast(0L)
                if (previewHostInjected != injected) {
                    previewHostInjected = injected
                }
            }
        }
    }

    fun onHostPlayingStateChanged(isPlaying: Boolean) {
        if (isDisposed() || activePreviewTrackKey == null) return
        Snapshot.withMutableSnapshot {
            if (activePreviewTrackKey != null) {
                previewIsPlaying = isPlaying
            }
        }
    }

    fun nudgeDraftOffset(trackKey: String, deltaMs: Long) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val updated = if (deltaMs == 0L) {
                batchCoordinator.resetDraftOffset(trackKey)
            } else {
                batchCoordinator.adjustDraftOffset(trackKey, deltaMs)
            } ?: return@execute
            if (activePreviewTrackKey == trackKey) {
                val wasInjected = previewHostInjected
                val shifted = shiftDocumentTimestamps(updated.document, updated.userOffsetMs)
                val audioPath = Path.of(updated.audioPath)
                PlaybackBridgeRegistry.setPreview(audioPath, LyricsFormatters.toSpl(shifted))
                SpwLyricsReloadBridge.reloadIfCurrentlyPlaying(audioPath)
                Snapshot.withMutableSnapshot {
                    if (activePreviewTrackKey == trackKey) {
                        activePreviewDraft = updated
                        previewHostInjected = wasInjected || PlaybackBridgeRegistry.hostPreviewInjected
                    }
                }
                Thread({
                    runCatching { Thread.sleep(350L) }
                    if (!isDisposed() && activePreviewTrackKey == trackKey) {
                        val injectedNow = PlaybackBridgeRegistry.hostPreviewInjected
                        Snapshot.withMutableSnapshot {
                            if (activePreviewTrackKey == trackKey) {
                                previewHostInjected = injectedNow
                            }
                        }
                    }
                }, "spw-lt-nudge-sync").apply { isDaemon = true }.start()
            }
            Snapshot.withMutableSnapshot {
                statusBanner = "《${updated.title}》时间偏移已调整为 ${updated.userOffsetMs} ms"
            }
        }
    }

    fun saveSingleDraft(trackKey: String) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            if (activePreviewTrackKey == trackKey) {
                PlaybackBridgeRegistry.clearPreview()
                clearPreviewLocalState()
            }
            val res = batchCoordinator.saveSingleDraft(trackKey, exportFormatOption, retrievalOrder)
            val backups = backupService.listBatches()
            val trackBackups = backupService.listBackedUpTracks()
            val msg = res.fold(
                onSuccess = { out -> out.message + (out.conflict?.let { "（注意：${it.message}）" } ?: "") },
                onFailure = { err -> "保存失败：${err.message}" }
            )
            Snapshot.withMutableSnapshot {
                backupBatches = backups
                backedUpTracks = trackBackups
                statusBanner = msg
            }
        }
    }

    fun saveAllHighConfidenceDrafts() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val msg = batchCoordinator.saveAllHighConfidenceDrafts(exportFormatOption, retrievalOrder)
            Snapshot.withMutableSnapshot { statusBanner = msg }
        }
    }

    fun flushDeferredCommitsNow() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val count = batchCoordinator.tryFlushDeferredCommits(exportFormatOption, retrievalOrder)
            Snapshot.withMutableSnapshot {
                statusBanner = if (count > 0) "已补提交 $count 首待切歌内嵌歌词" else "仍有文件被播放占用，请切歌或暂停后自动重试"
            }
        }
    }

    fun archiveConflictSidecar(trackKey: String) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val res = batchCoordinator.archiveConflictSidecar(trackKey)
            val backups = backupService.listBatches()
            Snapshot.withMutableSnapshot {
                backupBatches = backups
                statusBanner = res.fold(
                    onSuccess = { it },
                    onFailure = { "归档旧外挂失败：${it.message}" }
                )
            }
        }
    }

    fun onHostPlaybackChanged() {
        if (isDisposed()) return
        if (activePreviewTrackKey != null && System.currentTimeMillis() - previewStartedAtMs.get() > 1_800L) {
            val currentPath = runCatching { WorkshopApi.playback.getCurrentMediaItem()?.path }.getOrNull()
            if (!currentPath.isNullOrBlank() && !PlaybackBridgeRegistry.isPreviewingTrackPath(currentPath)) {
                PlaybackBridgeRegistry.clearPreview()
                clearPreviewLocalState()
            }
        }
        if (batchState.deferredCount == 0) return
        val now = System.currentTimeMillis()
        val prev = lastPlaybackFlushMs.get()
        if (now - prev < 500L || !lastPlaybackFlushMs.compareAndSet(prev, now)) return
        ioExecutor.execute {
            if (isDisposed()) return@execute
            Thread.sleep(350L) // 给 BASS 一点释放旧文件句柄的时间
            batchCoordinator.tryFlushDeferredCommits(exportFormatOption, retrievalOrder)
        }
    }

    private fun clearPreviewLocalState() {
        Snapshot.withMutableSnapshot {
            activePreviewTrackKey = null
            activePreviewDraft = null
            previewPositionMs = 0L
            previewIsPlaying = false
            previewHostInjected = false
        }
    }

    fun openSpwLyricsSearch() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val res = SpwLyricsCompanionBridge.openSearchForCurrentTrack()
            val companion = SpwLyricsCompanionBridge.probeStatus()
            Snapshot.withMutableSnapshot {
                companionStatus = companion
                statusBanner = res.getOrElse { it.message ?: "唤起 SPW-Lyrics 搜词失败" }
            }
        }
    }

    fun relaySpwLyricsCurrentTrack() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val companion = SpwLyricsCompanionBridge.probeStatus()
            Snapshot.withMutableSnapshot { companionStatus = companion }
            if (!companion.detected || !companion.hasRelayableLineLyrics || companion.trackPath.isBlank()) {
                Snapshot.withMutableSnapshot { statusBanner = "SPW-Lyrics 当前未提供可接力的在线逐行歌词" }
                return@execute
            }
            val key = PathRules.normalizePathKey(companion.trackPath)
            val matched = results.firstOrNull { PathRules.normalizePathKey(it.track.rawPath) == key }
                ?: run {
                    val resolved = PathRules.resolveLocalAudioPath(companion.trackPath).getOrNull()
                    if (resolved == null) {
                        Snapshot.withMutableSnapshot { statusBanner = "当前播放曲目不是本地可写文件，无法接力对齐" }
                        return@execute
                    }
                    TrackLyricsScanResult(
                        track = LibraryTrackInfo("", companion.trackTitle, companion.trackArtist, "", companion.trackPath, 0L),
                        localPath = resolved.toString(),
                        extension = PathRules.extensionOf(resolved.toString()),
                        isLocalWritable = true,
                        unwritableReason = null,
                        effectiveOrigin = LyricsOrigin.SPL,
                        effectiveCategory = LyricsCategory.LINE_SYNCED,
                        probes = emptyList(),
                        scannedAtEpochMs = System.currentTimeMillis()
                    )
                }

            batchCoordinator.startBatch(
                tracks = listOf(matched),
                settingsProvider = { alignmentSettings },
                exportOptionProvider = { exportFormatOption },
                retrievalOrderProvider = { retrievalOrder },
                ensureWorkerReady = ::ensureWorkerReadyBlocking,
                sourceTextOverrideByTrackKey = mapOf(key to companion.relaySplText)
            )
            Snapshot.withMutableSnapshot {
                activeTab = WorkbenchTab.REVIEW
                statusBanner = "已接力 SPW-Lyrics 在线逐行歌词《${companion.trackTitle}》进入本地逐字对齐"
            }
        }
    }

    fun startScan(forceRefresh: Boolean = false) {
        val cancelToken = AtomicBoolean(false)
        synchronized(stateLock) {
            if (disposed) return
            activeScanCancel?.set(true)
            activeScanCancel = cancelToken
        }

        Snapshot.withMutableSnapshot {
            isScanning = true
            scanProgress = 0
            scanTotal = 0
            if (forceRefresh) statusBanner = null
        }

        ioExecutor.execute {
            if (cancelToken.get() || isDisposed()) return@execute
            if (!runCatching { WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ) }.getOrDefault(false)) {
                Snapshot.withMutableSnapshot {
                    isScanning = false
                    statusBanner = "未授予「读取音乐库」权限，请在插件管理中授权后重试。"
                }
                return@execute
            }

            val order = SpwLyricsTagBridge.readLyricsRetrievalOrder()
            val tracks = runCatching {
                WorkshopApi.library.getAllTracks()
                    .toCompletableFuture()
                    .get(30, TimeUnit.SECONDS)
            }.getOrElse { err ->
                TimingLog.warn("读取宿主曲库失败", err)
                Snapshot.withMutableSnapshot {
                    isScanning = false
                    statusBanner = "读取曲库失败：${err.javaClass.simpleName}"
                }
                return@execute
            }.map { track ->
                LibraryTrackInfo(
                    id = track.id,
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    rawPath = track.path,
                    durationMs = track.duration
                )
            }

            if (cancelToken.get() || isDisposed()) return@execute
            Snapshot.withMutableSnapshot {
                scanTotal = tracks.size
                retrievalOrder = order
            }

            val summary = scanner.scan(
                tracks = tracks,
                retrievalOrder = order,
                executor = scannerExecutor,
                cancelFlag = cancelToken,
                forceRefresh = forceRefresh,
                onProgress = { done, total ->
                    if (!cancelToken.get() && !isDisposed()) {
                        Snapshot.withMutableSnapshot {
                            scanProgress = done
                            scanTotal = total
                        }
                    }
                }
            )

            if (cancelToken.get() || isDisposed()) return@execute
            Snapshot.withMutableSnapshot {
                isScanning = false
                results = summary.results
                scanDurationMs = summary.durationMs
                scanCacheHits = summary.cacheHits
                if (!summary.cacheWarning.isNullOrBlank()) {
                    statusBanner = "扫描缓存警告：${summary.cacheWarning}"
                }
            }
        }
    }

    fun restoreBackupBatch(batchId: String) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val batchTrackKeys = backupService.listBatchTrackKeys(batchId)
            if (activePreviewTrackKey != null && activePreviewTrackKey in batchTrackKeys) {
                PlaybackBridgeRegistry.clearPreview()
                clearPreviewLocalState()
            }
            val result = backupService.restoreBatch(batchId)
            val backups = backupService.listBatches()
            val trackBackups = backupService.listBackedUpTracks()
            if (result.isSuccess) {
                batchCoordinator.markTrackRestored(batchTrackKeys)
            }
            Snapshot.withMutableSnapshot {
                backupBatches = backups
                backedUpTracks = trackBackups
                statusBanner = result.fold(
                    onSuccess = { it },
                    onFailure = { "恢复备份失败：${it.message}" }
                )
            }
            if (result.isSuccess) {
                startScan(forceRefresh = true)
            }
        }
    }

    fun restoreTrackToOriginal(audioPathStr: String) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val key = PathRules.normalizePathKey(audioPathStr)
            if (activePreviewTrackKey == key) {
                PlaybackBridgeRegistry.clearPreview()
                clearPreviewLocalState()
            }
            val result = backupService.restoreTrackToOriginal(Path.of(audioPathStr))
            val backups = backupService.listBatches()
            val trackBackups = backupService.listBackedUpTracks()
            if (result.isSuccess) {
                batchCoordinator.markTrackRestored(setOf(key))
            }
            Snapshot.withMutableSnapshot {
                backupBatches = backups
                backedUpTracks = trackBackups
                statusBanner = result.fold(
                    onSuccess = { it },
                    onFailure = { "还原原始歌词失败：${it.message}" }
                )
            }
            if (result.isSuccess) {
                startScan(forceRefresh = true)
            }
        }
    }

    fun deleteBackupBatch(batchId: String) {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val result = backupService.deleteBatchToRecycleBin(batchId)
            val backups = backupService.listBatches()
            val trackBackups = backupService.listBackedUpTracks()
            Snapshot.withMutableSnapshot {
                backupBatches = backups
                backedUpTracks = trackBackups
                statusBanner = result.fold(
                    onSuccess = { it },
                    onFailure = { "清理备份批次失败：${it.message}" }
                )
            }
        }
    }

    fun restoreLatestBackup() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val latest = backupService.listBatches().firstOrNull()
            val batchTrackKeys = latest?.let { backupService.listBatchTrackKeys(it.batchId) } ?: emptySet()
            val result = backupService.restoreLatest()
            val backups = backupService.listBatches()
            val trackBackups = backupService.listBackedUpTracks()
            if (result.isSuccess && batchTrackKeys.isNotEmpty()) {
                batchCoordinator.markTrackRestored(batchTrackKeys)
            }
            Snapshot.withMutableSnapshot {
                backupBatches = backups
                backedUpTracks = trackBackups
                statusBanner = result.fold(
                    onSuccess = { it },
                    onFailure = { "恢复备份失败：${it.message}" }
                )
            }
            if (result.isSuccess) {
                startScan(forceRefresh = true)
            }
        }
    }

    fun reloadCurrentPlayingLyrics() {
        ioExecutor.execute {
            if (isDisposed()) return@execute
            val reload = SpwLyricsReloadBridge.reloadCurrentTrack()
            Snapshot.withMutableSnapshot { statusBanner = reload.message }
        }
    }

    private fun ensureWorkerReadyBlocking(onHint: (String) -> Unit): Result<WorkerHealth> {
        Snapshot.withMutableSnapshot {
            isStartingWorker = true
            workerStartHint = "正在自动启动本地对齐引擎..."
        }
        return try {
            val res = workerManager.ensureRunning { hint ->
                if (!isDisposed()) {
                    Snapshot.withMutableSnapshot { workerStartHint = hint }
                    onHint(hint)
                }
            }
            res.onSuccess { health -> Snapshot.withMutableSnapshot { workerHealth = health } }
                .onFailure { Snapshot.withMutableSnapshot { workerHealth = WorkerHealth(online = false, message = "引擎启动失败") } }
            res
        } finally {
            Snapshot.withMutableSnapshot {
                isStartingWorker = false
                workerStartHint = ""
            }
        }
    }

    private fun isDisposed(): Boolean = synchronized(stateLock) { disposed }

    fun dispose() {
        val scanCancel: AtomicBoolean?
        synchronized(stateLock) {
            if (disposed) return
            disposed = true
            scanCancel = activeScanCancel
            activeScanCancel = null
        }
        scanCancel?.set(true)
        PlaybackBridgeRegistry.clearPreview()
        batchCoordinator.dispose()
        workerManager.stopOwnedProcess()
        scannerExecutor.shutdownNow()
        ioExecutor.shutdown()
        runCatching { ioExecutor.awaitTermination(2, TimeUnit.SECONDS) }
    }

    companion object {
        private val scannerThreadIdx = AtomicInteger(0)
    }
}
