package com.spw.lyrics.timing

import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class BatchCoordinatorSnapshot(
    val batchId: String = "",
    val items: List<BatchTrackItem> = emptyList(),
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val autoSaveHighConfidence: Boolean = false,
    val activeTrackKey: String? = null,
    val activeStageText: String = "",
    val activeProgressPct: Int = 0,
    val modelDownload: ModelDownloadStatus = ModelDownloadStatus(),
    val warning: String? = null
) {
    val queuedCount: Int get() = items.count { it.status == BatchItemStatus.QUEUED || it.status == BatchItemStatus.RUNNING }
    val draftReadyCount: Int get() = items.count { it.status == BatchItemStatus.DRAFT_READY }
    val savedCount: Int get() = items.count { it.status == BatchItemStatus.SAVED }
    val deferredCount: Int get() = items.count { it.status == BatchItemStatus.DEFERRED_SAVE }
    val failedCount: Int get() = items.count { it.status == BatchItemStatus.FAILED || it.status == BatchItemStatus.CANCELLED }
    val hasResumableWork: Boolean get() = items.any { it.status == BatchItemStatus.QUEUED }
}

/**
 * Stage 3 批量逐字对齐调度器（纯 JVM，严禁引用 Compose 或 Swing）。
 * 严格遵循锁分离原则：私有 stateLock 仅保护内存状态读写，HTTP 推理与磁盘写入均在锁外执行。
 */
internal class BatchAlignmentCoordinator(
    private val scanner: LibraryLyricsScanner = LibraryLyricsScanner(),
    private val workerClient: AlignmentWorkerClient = AlignmentWorkerClient(),
    private val saveService: LyricsSaveService = LyricsSaveService(),
    private val backupService: LyricsBackupService = LyricsBackupService(),
    private val draftStore: DraftStore = DraftStore(),
    private val jobStore: BatchJobStore = BatchJobStore(),
    private val onSnapshotChanged: (BatchCoordinatorSnapshot) -> Unit = {},
    private val onToast: (String, Boolean) -> Unit = { _, _ -> },
    private val onTrackSaved: (String) -> Unit = {}
) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "spw-lt-batch").apply { isDaemon = true }
    }
    private val stateLock = Any()

    private var disposed = false
    private var initializedFromDisk = false
    private var activeRunCancel: AtomicBoolean? = null
    private var snapshot = BatchCoordinatorSnapshot()
    private val sourceOverrides = LinkedHashMap<String, String>()

    fun currentSnapshot(): BatchCoordinatorSnapshot = synchronized(stateLock) { snapshot }

    fun initFromDisk() {
        val loaded = jobStore.load()
        val emitted: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            if (disposed || initializedFromDisk) return
            initializedFromDisk = true
            snapshot = snapshot.copy(
                batchId = loaded.batchId,
                items = loaded.items,
                isPaused = loaded.items.any { it.status == BatchItemStatus.QUEUED },
                warning = loaded.warning
            )
            emitted = snapshot
        }
        onSnapshotChanged(emitted)
    }

    fun setAutoSaveHighConfidence(enabled: Boolean, persist: Boolean = true) {
        val updated: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            snapshot = snapshot.copy(autoSaveHighConfidence = enabled)
            updated = snapshot
        }
        if (persist) persistSnapshot(updated)
        onSnapshotChanged(updated)
    }

    fun startBatch(
        tracks: List<TrackLyricsScanResult>,
        settingsProvider: () -> AlignmentSettings,
        exportOptionProvider: () -> ExportFormatOption,
        retrievalOrderProvider: () -> List<LyricsOrigin>,
        ensureWorkerReady: ((String) -> Unit) -> Result<WorkerHealth>,
        sourceTextOverrideByTrackKey: Map<String, String> = emptyMap(),
        autoSaveOverride: Boolean? = null
    ) {
        val writableTracks = tracks.filter { it.isLocalWritable }
        if (writableTracks.isEmpty()) return

        val cancelPrev: AtomicBoolean?
        val updated: BatchCoordinatorSnapshot
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            if (disposed) return
            cancelPrev = activeRunCancel
            activeRunCancel = null

            sourceTextOverrideByTrackKey.forEach { (k, v) ->
                if (v.isNotBlank()) sourceOverrides[k] = v
            }

            val batchId = snapshot.batchId.takeIf { it.isNotBlank() && snapshot.items.isNotEmpty() }
                ?: "batch-$now"
            val itemMap = LinkedHashMap<String, BatchTrackItem>(snapshot.items.size + writableTracks.size)
            for (existing in snapshot.items) {
                itemMap[existing.trackKey] = existing
            }
            for (tr in writableTracks) {
                val key = PathRules.normalizePathKey(tr.track.rawPath)
                itemMap[key] = BatchTrackItem(
                    trackKey = key,
                    audioPath = tr.localPath,
                    trackId = tr.track.id,
                    title = tr.track.title.ifBlank { "(未知曲名)" },
                    artist = tr.track.artist,
                    effectiveOrigin = tr.effectiveOrigin,
                    status = BatchItemStatus.QUEUED,
                    stageText = "排队中",
                    progressPct = 0,
                    updatedAtMs = now
                )
            }
            snapshot = snapshot.copy(
                batchId = batchId,
                autoSaveHighConfidence = autoSaveOverride ?: snapshot.autoSaveHighConfidence,
                items = itemMap.values.toList(),
                isPaused = false,
                warning = null
            )
            updated = snapshot
        }
        cancelPrev?.set(true)
        persistSnapshot(updated)
        onSnapshotChanged(updated)
        launchWorkerLoop(settingsProvider, exportOptionProvider, retrievalOrderProvider, ensureWorkerReady)
    }

    fun resume(
        settingsProvider: () -> AlignmentSettings,
        exportOptionProvider: () -> ExportFormatOption,
        retrievalOrderProvider: () -> List<LyricsOrigin>,
        ensureWorkerReady: ((String) -> Unit) -> Result<WorkerHealth>
    ) {
        val shouldLaunch: Boolean
        val updated: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            if (disposed || snapshot.isRunning) return
            shouldLaunch = snapshot.items.any { it.status == BatchItemStatus.QUEUED }
            snapshot = snapshot.copy(isPaused = false)
            updated = snapshot
        }
        onSnapshotChanged(updated)
        if (shouldLaunch) {
            launchWorkerLoop(settingsProvider, exportOptionProvider, retrievalOrderProvider, ensureWorkerReady)
        }
    }

    fun pause() {
        val token: AtomicBoolean?
        val updated: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            token = activeRunCancel
            val pausedItems = snapshot.items.map { item ->
                if (item.status == BatchItemStatus.RUNNING) {
                    item.copy(status = BatchItemStatus.QUEUED, stageText = "已暂停，等待继续", progressPct = 0)
                } else {
                    item
                }
            }
            snapshot = snapshot.copy(
                items = pausedItems,
                isRunning = false,
                isPaused = true,
                activeTrackKey = null,
                activeStageText = "",
                activeProgressPct = 0
            )
            updated = snapshot
        }
        token?.set(true)
        persistSnapshot(updated)
        onSnapshotChanged(updated)
    }

    fun cancelAll() {
        val token: AtomicBoolean?
        val updated: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            token = activeRunCancel
            val nextItems = snapshot.items.map { item ->
                if (item.status == BatchItemStatus.QUEUED || item.status == BatchItemStatus.RUNNING) {
                    item.copy(status = BatchItemStatus.CANCELLED, stageText = "已取消", progressPct = 0)
                } else {
                    item
                }
            }
            snapshot = snapshot.copy(
                items = nextItems,
                isRunning = false,
                isPaused = false,
                activeTrackKey = null,
                activeStageText = "",
                activeProgressPct = 0
            )
            updated = snapshot
        }
        token?.set(true)
        persistSnapshot(updated)
        onSnapshotChanged(updated)
    }

    fun clearAll() {
        val token: AtomicBoolean?
        val updated: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            token = activeRunCancel
            sourceOverrides.clear()
            snapshot = BatchCoordinatorSnapshot(
                batchId = "",
                autoSaveHighConfidence = snapshot.autoSaveHighConfidence
            )
            updated = snapshot
        }
        token?.set(true)
        persistSnapshot(updated)
        onSnapshotChanged(updated)
    }

    fun retryItem(
        trackKey: String,
        settingsProvider: () -> AlignmentSettings,
        exportOptionProvider: () -> ExportFormatOption,
        retrievalOrderProvider: () -> List<LyricsOrigin>,
        ensureWorkerReady: ((String) -> Unit) -> Result<WorkerHealth>
    ) {
        val isRunningNow: Boolean
        val updated: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            if (disposed) return
            val nextItems = snapshot.items.map { item ->
                if (item.trackKey == trackKey) {
                    item.copy(
                        status = BatchItemStatus.QUEUED,
                        stageText = "排队重试",
                        progressPct = 0,
                        errorMessage = null,
                        updatedAtMs = System.currentTimeMillis()
                    )
                } else {
                    item
                }
            }
            snapshot = snapshot.copy(items = nextItems, isPaused = false)
            updated = snapshot
            isRunningNow = snapshot.isRunning
        }
        persistSnapshot(updated)
        onSnapshotChanged(updated)
        if (!isRunningNow) {
            launchWorkerLoop(settingsProvider, exportOptionProvider, retrievalOrderProvider, ensureWorkerReady)
        }
    }

    fun loadDraft(trackKey: String): StoredDraft? = draftStore.load(trackKey)

    fun adjustDraftOffset(trackKey: String, deltaMs: Long): StoredDraft? {
        val draft = draftStore.load(trackKey) ?: return null
        val updatedDraft = draft.copy(userOffsetMs = (draft.userOffsetMs + deltaMs).coerceIn(-10_000L, 10_000L))
        draftStore.save(updatedDraft).getOrElse { return null }
        updateItem(trackKey) { it.copy(userOffsetMs = updatedDraft.userOffsetMs, updatedAtMs = System.currentTimeMillis()) }
        persistCurrent()
        return updatedDraft
    }

    fun resetDraftOffset(trackKey: String): StoredDraft? {
        val draft = draftStore.load(trackKey) ?: return null
        val updatedDraft = draft.copy(userOffsetMs = 0L)
        draftStore.save(updatedDraft).getOrElse { return null }
        updateItem(trackKey) { it.copy(userOffsetMs = 0L, updatedAtMs = System.currentTimeMillis()) }
        persistCurrent()
        return updatedDraft
    }

    fun saveSingleDraft(
        trackKey: String,
        exportOption: ExportFormatOption,
        retrievalOrder: List<LyricsOrigin>,
        batchId: String? = null
    ): Result<SaveOutcome> = runCatching {
        val draft = draftStore.load(trackKey) ?: error("未找到该曲目的已对齐草稿")
        val item = currentSnapshot().items.firstOrNull { it.trackKey == trackKey }
        val resolvedBatchId = batchId?.takeIf { it.isNotBlank() }
            ?: "save-${System.currentTimeMillis()}"
        val format = exportOption.resolveFormat(item?.effectiveOrigin ?: draft.effectiveOrigin)
        val shifted = shiftDocumentTimestamps(draft.document, draft.userOffsetMs)
        val outcome = saveService.saveAlignedTrack(
            audioPath = Path.of(draft.audioPath),
            alignedDoc = shifted,
            format = format,
            retrievalOrder = retrievalOrder,
            batchId = resolvedBatchId
        ).getOrThrow()

        updateItem(trackKey) { prev ->
            if (outcome.deferred) {
                prev.copy(
                    status = BatchItemStatus.DEFERRED_SAVE,
                    savedMessage = outcome.message,
                    errorMessage = null,
                    updatedAtMs = System.currentTimeMillis()
                )
            } else {
                prev.copy(
                    status = BatchItemStatus.SAVED,
                    savedMessage = outcome.message,
                    errorMessage = null,
                    conflictMessage = outcome.conflict?.message,
                    conflictSidecarPath = outcome.conflict?.conflictingPath?.toString(),
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
        persistCurrent()
        if (!outcome.deferred) {
            onTrackSaved(trackKey)
        }
        outcome
    }

    fun saveAllHighConfidenceDrafts(
        exportOption: ExportFormatOption,
        retrievalOrder: List<LyricsOrigin>
    ): String {
        val snap = currentSnapshot()
        val targets = snap.items.filter {
            it.status == BatchItemStatus.DRAFT_READY && it.confidenceBucket() == ConfidenceBucket.HIGH
        }
        if (targets.isEmpty()) return "当前没有待保存的高置信度草稿"

        val sharedBatchId = "batch-${System.currentTimeMillis()}"
        var saved = 0
        var deferred = 0
        var failed = 0
        for (item in targets) {
            val res = saveSingleDraft(item.trackKey, exportOption, retrievalOrder, batchId = sharedBatchId)
            res.fold(
                onSuccess = { out -> if (out.deferred) deferred++ else saved++ },
                onFailure = { err ->
                    failed++
                    updateItem(item.trackKey) { it.copy(errorMessage = err.message) }
                }
            )
        }
        persistCurrent()
        return buildString {
            append("批量保存高置信度完成：成功 $saved 首")
            if (deferred > 0) append("，待切歌提交 $deferred 首")
            if (failed > 0) append("，失败 $failed 首")
        }
    }

    fun tryFlushDeferredCommits(
        exportOption: ExportFormatOption,
        retrievalOrder: List<LyricsOrigin>
    ): Int {
        val deferredItems = currentSnapshot().items.filter { it.status == BatchItemStatus.DEFERRED_SAVE }
        if (deferredItems.isEmpty()) return 0

        var committed = 0
        for (item in deferredItems) {
            val res = saveSingleDraft(item.trackKey, exportOption, retrievalOrder)
            val outcome = res.getOrNull() ?: continue
            if (!outcome.deferred) {
                committed++
            }
        }
        if (committed > 0) {
            onToast("切歌释放占用，已自动补提交 $committed 首内嵌歌词", true)
        }
        return committed
    }

    fun archiveConflictSidecar(trackKey: String): Result<String> = runCatching {
        val item = currentSnapshot().items.firstOrNull { it.trackKey == trackKey }
            ?: error("未找到对应队列项")
        val sidecarStr = item.conflictSidecarPath ?: error("该曲目当前无冲突外挂记录")
        val audioPath = Path.of(item.audioPath)
        val msg = backupService.archiveSidecarToBackup(audioPath, Path.of(sidecarStr)).getOrThrow()
        updateItem(trackKey) {
            it.copy(
                conflictMessage = null,
                conflictSidecarPath = null,
                savedMessage = msg,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        persistCurrent()
        SpwLyricsReloadBridge.reloadIfCurrentlyPlaying(audioPath)
        onTrackSaved(trackKey)
        msg
    }

    fun markTrackRestored(trackKeys: Set<String>) {
        if (trackKeys.isEmpty()) return
        val emitted: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            if (disposed) return
            val next = snapshot.items.map { item ->
                if (item.trackKey in trackKeys &&
                    (item.status == BatchItemStatus.SAVED || item.status == BatchItemStatus.DEFERRED_SAVE)
                ) {
                    item.copy(
                        status = BatchItemStatus.DRAFT_READY,
                        stageText = "已回滚原始歌词",
                        savedMessage = null,
                        conflictMessage = null,
                        conflictSidecarPath = null,
                        updatedAtMs = System.currentTimeMillis()
                    )
                } else {
                    item
                }
            }
            snapshot = snapshot.copy(items = next)
            emitted = snapshot
        }
        persistSnapshot(emitted)
        onSnapshotChanged(emitted)
    }

    private fun launchWorkerLoop(
        settingsProvider: () -> AlignmentSettings,
        exportOptionProvider: () -> ExportFormatOption,
        retrievalOrderProvider: () -> List<LyricsOrigin>,
        ensureWorkerReady: ((String) -> Unit) -> Result<WorkerHealth>
    ) {
        val runToken = AtomicBoolean(false)
        synchronized(stateLock) {
            if (disposed || snapshot.isRunning) return
            activeRunCancel = runToken
            snapshot = snapshot.copy(isRunning = true, isPaused = false)
        }
        onSnapshotChanged(currentSnapshot())

        executor.execute {
            try {
                while (!runToken.get() && !isDisposed()) {
                    val nextItem = synchronized(stateLock) {
                        snapshot.items.firstOrNull { it.status == BatchItemStatus.QUEUED }
                    } ?: break

                    val health = workerClient.checkHealth()
                    if (!health.online) {
                        updateActiveProgress(nextItem.trackKey, "唤醒对齐引擎", 0)
                        val started = ensureWorkerReady { hint ->
                            if (!runToken.get() && !isDisposed()) {
                                updateActiveProgress(nextItem.trackKey, hint, 0)
                            }
                        }
                        if (started.isFailure) {
                            val errMsg = started.exceptionOrNull()?.message ?: "引擎启动失败"
                            updateItem(nextItem.trackKey) {
                                it.copy(
                                    status = BatchItemStatus.FAILED,
                                    stageText = "引擎启动失败",
                                    errorMessage = errMsg,
                                    updatedAtMs = System.currentTimeMillis()
                                )
                            }
                            persistCurrent()
                            onToast("批量对齐中断：$errMsg", false)
                            break
                        }
                    }

                    updateItem(nextItem.trackKey) {
                        it.copy(status = BatchItemStatus.RUNNING, stageText = "读取源歌词", progressPct = 2)
                    }
                    updateActiveProgress(nextItem.trackKey, "读取源歌词", 2)

                    val overrideText = synchronized(stateLock) { sourceOverrides[nextItem.trackKey] }
                    val sourceText = overrideText ?: runCatching {
                        readSourceLyricsForItem(nextItem)
                    }.getOrNull()

                    if (sourceText.isNullOrBlank()) {
                        updateItem(nextItem.trackKey) {
                            it.copy(
                                status = BatchItemStatus.FAILED,
                                stageText = "无可用源歌词",
                                errorMessage = "未读取到可用的逐行源歌词文本",
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                        persistCurrent()
                        continue
                    }

                    val parsed = LyricsClassifier.parseLineSyncedToIr(sourceText)
                    if (parsed.lines.isEmpty()) {
                        updateItem(nextItem.trackKey) {
                            it.copy(
                                status = BatchItemStatus.FAILED,
                                stageText = "格式无效",
                                errorMessage = "源歌词未包含有效时间戳行",
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                        persistCurrent()
                        continue
                    }

                    val settings = settingsProvider()
                    val alignedRes = workerClient.alignBlocking(
                        audioPath = nextItem.audioPath,
                        document = parsed,
                        vocalSeparation = settings.vocalSeparation,
                        globalOffset = settings.globalOffset,
                        modelVariant = settings.modelVariant,
                        cancelFlag = runToken,
                        onProgress = { prog ->
                            if (!runToken.get() && !isDisposed()) {
                                val label = prog.stageDisplayName()
                                updateActiveProgress(nextItem.trackKey, label, prog.progress, prog.modelDownload)
                                updateItem(nextItem.trackKey) {
                                    it.copy(stageText = label, progressPct = prog.progress)
                                }
                            }
                        }
                    )

                    if (runToken.get() || isDisposed()) {
                        updateItem(nextItem.trackKey) {
                            val paused = currentSnapshot().isPaused
                            it.copy(
                                status = if (paused) BatchItemStatus.QUEUED else BatchItemStatus.CANCELLED,
                                stageText = if (paused) "已暂停" else "已取消",
                                progressPct = 0
                            )
                        }
                        persistCurrent()
                        break
                    }

                    val alignedDoc = alignedRes.getOrElse { err ->
                        updateItem(nextItem.trackKey) {
                            it.copy(
                                status = BatchItemStatus.FAILED,
                                stageText = "对齐失败",
                                progressPct = 0,
                                errorMessage = err.message ?: err.javaClass.simpleName,
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                        persistCurrent()
                        continue
                    }

                    val draft = StoredDraft(
                        trackKey = nextItem.trackKey,
                        audioPath = nextItem.audioPath,
                        title = nextItem.title,
                        artist = nextItem.artist,
                        effectiveOrigin = nextItem.effectiveOrigin,
                        document = alignedDoc,
                        userOffsetMs = 0L
                    )
                    draftStore.save(draft)

                    val snapNow = currentSnapshot()
                    val shouldAutoSave = snapNow.autoSaveHighConfidence && alignedDoc.overallConfidence >= 85f
                    if (shouldAutoSave) {
                        val format = exportOptionProvider().resolveFormat(nextItem.effectiveOrigin)
                        val saveRes = saveService.saveAlignedTrack(
                            audioPath = Path.of(nextItem.audioPath),
                            alignedDoc = alignedDoc,
                            format = format,
                            retrievalOrder = retrievalOrderProvider(),
                            batchId = snapNow.batchId.takeIf { it.isNotBlank() }
                        )
                        saveRes.fold(
                            onSuccess = { out ->
                                updateItem(nextItem.trackKey) {
                                    it.copy(
                                        status = if (out.deferred) BatchItemStatus.DEFERRED_SAVE else BatchItemStatus.SAVED,
                                        stageText = if (out.deferred) "待切歌提交" else "已自动保存",
                                        progressPct = 100,
                                        overallConfidence = alignedDoc.overallConfidence,
                                        engineInfo = alignedDoc.engineInfo,
                                        savedMessage = out.message,
                                        conflictMessage = out.conflict?.message,
                                        conflictSidecarPath = out.conflict?.conflictingPath?.toString(),
                                        errorMessage = null,
                                        updatedAtMs = System.currentTimeMillis()
                                    )
                                }
                                if (!out.deferred) onTrackSaved(nextItem.trackKey)
                            },
                            onFailure = { err ->
                                updateItem(nextItem.trackKey) {
                                    it.copy(
                                        status = BatchItemStatus.DRAFT_READY,
                                        stageText = "草稿就绪（保存失败）",
                                        progressPct = 100,
                                        overallConfidence = alignedDoc.overallConfidence,
                                        engineInfo = alignedDoc.engineInfo,
                                        errorMessage = err.message,
                                        updatedAtMs = System.currentTimeMillis()
                                    )
                                }
                            }
                        )
                    } else {
                        updateItem(nextItem.trackKey) {
                            it.copy(
                                status = BatchItemStatus.DRAFT_READY,
                                stageText = "草稿待复核",
                                progressPct = 100,
                                overallConfidence = alignedDoc.overallConfidence,
                                engineInfo = alignedDoc.engineInfo,
                                errorMessage = null,
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                    }
                    persistCurrent()
                }
            } finally {
                val finishedSnap: BatchCoordinatorSnapshot
                synchronized(stateLock) {
                    if (activeRunCancel === runToken) activeRunCancel = null
                    snapshot = snapshot.copy(
                        isRunning = false,
                        activeTrackKey = null,
                        activeStageText = "",
                        activeProgressPct = 0,
                        modelDownload = ModelDownloadStatus()
                    )
                    finishedSnap = snapshot
                }
                persistSnapshot(finishedSnap)
                onSnapshotChanged(finishedSnap)
            }
        }
    }

    private fun readSourceLyricsForItem(item: BatchTrackItem): String? {
        val dummyTrack = TrackLyricsScanResult(
            track = LibraryTrackInfo(item.trackId, item.title, item.artist, "", item.audioPath, 0L),
            localPath = item.audioPath,
            extension = PathRules.extensionOf(item.audioPath),
            isLocalWritable = true,
            unwritableReason = null,
            effectiveOrigin = item.effectiveOrigin,
            effectiveCategory = LyricsCategory.LINE_SYNCED,
            probes = emptyList(),
            scannedAtEpochMs = 0L
        )
        val currentText = scanner.readSourceLyricsText(dummyTrack, item.effectiveOrigin)
        if (currentText.isNullOrBlank() || LyricsClassifier.classify(currentText).category == LyricsCategory.WORD_SYNCED) {
            val backup = backupService.findOriginalCleanLyricsForTrack(Path.of(item.audioPath))
            if (backup != null) {
                TimingLog.info("复用写前原始逐行备份（批次 ${backup.first}）作为对齐输入，避免二次打轴误差累积")
                return backup.second
            }
        }
        return currentText
    }

    private fun updateActiveProgress(
        trackKey: String,
        stageText: String,
        pct: Int,
        modelDownload: ModelDownloadStatus = ModelDownloadStatus()
    ) {
        val emitted: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            if (disposed) return
            snapshot = snapshot.copy(
                activeTrackKey = trackKey,
                activeStageText = stageText,
                activeProgressPct = pct,
                modelDownload = modelDownload
            )
            emitted = snapshot
        }
        onSnapshotChanged(emitted)
    }

    private fun updateItem(trackKey: String, transform: (BatchTrackItem) -> BatchTrackItem) {
        val emitted: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            if (disposed) return
            val next = snapshot.items.map { if (it.trackKey == trackKey) transform(it) else it }
            snapshot = snapshot.copy(items = next)
            emitted = snapshot
        }
        onSnapshotChanged(emitted)
    }

    private fun persistCurrent() {
        persistSnapshot(currentSnapshot())
    }

    private fun persistSnapshot(snap: BatchCoordinatorSnapshot) {
        jobStore.save(snap.batchId, snap.autoSaveHighConfidence, snap.items)
            .onFailure { TimingLog.warn("保存批处理队列进度失败", it) }
    }

    private fun isDisposed(): Boolean = synchronized(stateLock) { disposed }

    fun dispose() {
        val token: AtomicBoolean?
        val toPersist: BatchCoordinatorSnapshot
        synchronized(stateLock) {
            if (disposed) return
            disposed = true
            token = activeRunCancel
            activeRunCancel = null
            val normalized = snapshot.items.map {
                if (it.status == BatchItemStatus.RUNNING) it.copy(status = BatchItemStatus.QUEUED, stageText = "等待续跑") else it
            }
            snapshot = snapshot.copy(items = normalized, isRunning = false)
            toPersist = snapshot
        }
        token?.set(true)
        persistSnapshot(toPersist)
        executor.shutdownNow()
        runCatching { executor.awaitTermination(1, TimeUnit.SECONDS) }
    }
}
