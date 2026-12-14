package com.spw.lyrics.timing

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class BackupActionRecord(
    val batchId: String,
    val audioPath: String,
    val formatLabel: String,
    val targetType: String,
    val targetPath: String,
    val existedBefore: Boolean,
    val backupFile: String?
)

internal data class BackupBatchSummary(
    val batchId: String,
    val createdAtMs: Long,
    val itemCount: Int,
    val previewLabel: String
)

internal data class BackedUpTrackSummary(
    val trackKey: String,
    val audioPath: String,
    val displayName: String,
    val earliestBatchId: String,
    val earliestOriginLabel: String,
    val backupCount: Int,
    val latestBackupMs: Long
)

/**
 * 写前自动备份与一键恢复服务，目录位于 ~/.spw-lyrics-timing/backups/<batchId>/。
 * 支持单次写入及整批共享 batchId 的累加备份、冲突外挂归档（移入回收站）、按批次一键恢复。
 */
internal class LyricsBackupService(
    private val baseDir: Path = TimingLog.dataDir().resolve("backups"),
    private val embeddedReader: (Path) -> String? = SpwLyricsTagBridge::readEmbeddedLyrics,
    private val embeddedWriter: (Path, String) -> Result<String> = SpwLyricsTagBridge::writeEmbeddedLyricsSafe,
    private val sidecarWriter: (Path, String) -> Result<Path> = SpwLyricsTagBridge::writeSidecarFileAtomic,
    private val reloader: (Path) -> Unit = { path -> SpwLyricsReloadBridge.reloadIfCurrentlyPlaying(path) }
) {
    private val manifestLock = Any()

    fun backupBeforeWrite(
        audioPath: Path,
        format: LyricsExportFormat,
        targetPath: Path,
        batchId: String? = null,
        recycleHelper: (Path) -> Unit = ::moveToRecycleBin
    ): Result<BackupActionRecord> = runCatching {
        synchronized(manifestLock) {
            val resolvedBatchId = batchId?.takeIf { it.isNotBlank() } ?: "batch-${System.currentTimeMillis()}"
            val batchDir = baseDir.resolve(resolvedBatchId)
            Files.createDirectories(batchDir)

            val isEmbedded = format.isEmbedded
            val targetType = if (isEmbedded) "embedded" else "sidecar"
            val existingRecord = findExistingManifestRecord(batchDir, resolvedBatchId, targetPath, targetType)
            if (existingRecord != null) {
                return@synchronized existingRecord
            }
            val existedBefore: Boolean
            val backupFileName: String?

            if (isEmbedded) {
                val prevEmbedded = embeddedReader(audioPath)
                existedBefore = prevEmbedded != null
                if (prevEmbedded != null) {
                    backupFileName = "${shortHash("${audioPath}_${System.nanoTime()}")}.embedded.txt"
                    Files.writeString(batchDir.resolve(backupFileName), prevEmbedded, StandardCharsets.UTF_8)
                } else {
                    backupFileName = null
                }
            } else {
                existedBefore = Files.isRegularFile(targetPath)
                if (existedBefore) {
                    backupFileName = "${shortHash("${targetPath}_${System.nanoTime()}")}.${targetPath.fileName}"
                    Files.copy(targetPath, batchDir.resolve(backupFileName), StandardCopyOption.REPLACE_EXISTING)
                } else {
                    backupFileName = null
                }
            }

            val record = BackupActionRecord(
                batchId = resolvedBatchId,
                audioPath = audioPath.toString(),
                formatLabel = format.label,
                targetType = targetType,
                targetPath = targetPath.toString(),
                existedBefore = existedBefore,
                backupFile = backupFileName
            )
            appendRecordToManifest(batchDir, resolvedBatchId, record)
            record
        }
    }

    /** 将高优先级旧外挂文件备份后移入系统回收站（严禁永久删除）。 */
    fun archiveSidecarToBackup(
        audioPath: Path,
        sidecarPath: Path,
        recycleFile: (Path) -> Unit = ::moveToRecycleBin
    ): Result<String> = runCatching {
        require(Files.isRegularFile(sidecarPath)) { "待归档的外挂歌词不存在：$sidecarPath" }
        val batchId = synchronized(manifestLock) {
            val id = "archive-${System.currentTimeMillis()}"
            val batchDir = baseDir.resolve(id)
            Files.createDirectories(batchDir)
            val backupName = "${shortHash("${sidecarPath}_${System.nanoTime()}")}.${sidecarPath.fileName}"
            Files.copy(sidecarPath, batchDir.resolve(backupName), StandardCopyOption.REPLACE_EXISTING)
            val record = BackupActionRecord(
                batchId = id,
                audioPath = audioPath.toString(),
                formatLabel = "归档旧外挂",
                targetType = "sidecar",
                targetPath = sidecarPath.toString(),
                existedBefore = true,
                backupFile = backupName
            )
            appendRecordToManifest(batchDir, id, record)
            id
        }
        recycleFile(sidecarPath)
        "已备份旧外挂并移入回收站（批次 $batchId，可随时回滚）"
    }

    fun listBatches(): List<BackupBatchSummary> {
        if (!Files.isDirectory(baseDir)) return emptyList()
        val summaries = ArrayList<BackupBatchSummary>()
        Files.list(baseDir).use { stream ->
            for (dir in stream) {
                if (!Files.isDirectory(dir)) continue
                val manifestPath = dir.resolve("manifest.json")
                if (!Files.isRegularFile(manifestPath)) continue
                val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
                val loaded = doc.load() as? JsonLoadResult.Loaded ?: continue
                val obj = loaded.value
                val batchId = obj.optString("batchId", dir.fileName.toString())
                val createdAt = obj.optLong("createdAt", 0L)
                val items = obj.optJSONArray("items") ?: JSONArray()
                val uniqueTargets = LinkedHashSet<String>()
                var firstTarget = ""
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    val tp = it.optString("targetPath").orEmpty()
                    val tt = it.optString("targetType").orEmpty()
                    val dedupKey = "${PathRules.normalizePathKey(tp)}|$tt"
                    if (uniqueTargets.add(dedupKey) && firstTarget.isEmpty()) {
                        firstTarget = tp
                    }
                }
                val count = if (uniqueTargets.isNotEmpty()) uniqueTargets.size else items.length()
                val firstName = runCatching { Path.of(firstTarget).fileName?.toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: batchId
                val label = if (count > 1) "$firstName 等 $count 项" else firstName
                summaries += BackupBatchSummary(
                    batchId = batchId,
                    createdAtMs = createdAt,
                    itemCount = count,
                    previewLabel = label
                )
            }
        }
        return summaries.sortedByDescending { it.createdAtMs }
    }

    fun listBackedUpTracks(): List<BackedUpTrackSummary> {
        if (!Files.isDirectory(baseDir)) return emptyList()
        data class TrackAcc(
            val audioPath: String,
            var earliestBatchId: String,
            var earliestOriginLabel: String,
            var foundCleanLineSynced: Boolean,
            val batchIds: LinkedHashSet<String>,
            var latestBackupMs: Long
        )
        val accMap = LinkedHashMap<String, TrackAcc>()
        val oldestFirst = listBatches().sortedBy { it.createdAtMs }
        for (batch in oldestFirst) {
            val batchDir = baseDir.resolve(batch.batchId)
            val manifestPath = batchDir.resolve("manifest.json")
            if (!Files.isRegularFile(manifestPath)) continue
            val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
            val loaded = doc.load() as? JsonLoadResult.Loaded ?: continue
            val items = loaded.value.optJSONArray("items") ?: continue
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val audioPathStr = obj.optString("audioPath").trim()
                val key = PathRules.normalizePathKey(audioPathStr)
                if (key.isEmpty()) continue
                val existedBefore = obj.optBoolean("existedBefore", false)
                val backupFile = obj.optString("backupFile", "").takeIf { it.isNotBlank() && it != "null" }
                val targetType = obj.optString("targetType", "")

                var label = when {
                    !existedBefore && targetType == "sidecar" -> "新建外挂"
                    !existedBefore -> "无原歌词"
                    else -> "原有歌词"
                }
                var isLineSynced = false
                if (existedBefore && backupFile != null) {
                    val candidate = batchDir.resolve(backupFile)
                    if (Files.isRegularFile(candidate)) {
                        val content = runCatching { Files.readString(candidate, StandardCharsets.UTF_8) }.getOrNull()
                        if (content != null) {
                            val cls = LyricsClassifier.classify(content)
                            isLineSynced = cls.category == LyricsCategory.LINE_SYNCED
                            label = when (cls.category) {
                                LyricsCategory.LINE_SYNCED -> "原始逐行"
                                LyricsCategory.WORD_SYNCED -> "原始逐字"
                                LyricsCategory.UNSYNCED_TEXT -> "纯文本"
                                else -> "原有歌词"
                            }
                        }
                    }
                }

                val existing = accMap[key]
                if (existing == null) {
                    accMap[key] = TrackAcc(
                        audioPath = audioPathStr,
                        earliestBatchId = batch.batchId,
                        earliestOriginLabel = label,
                        foundCleanLineSynced = isLineSynced,
                        batchIds = linkedSetOf(batch.batchId),
                        latestBackupMs = batch.createdAtMs
                    )
                } else {
                    existing.batchIds += batch.batchId
                    existing.latestBackupMs = maxOf(existing.latestBackupMs, batch.createdAtMs)
                    if (!existing.foundCleanLineSynced && isLineSynced) {
                        existing.earliestBatchId = batch.batchId
                        existing.earliestOriginLabel = label
                        existing.foundCleanLineSynced = true
                    }
                }
            }
        }
        return accMap.entries.map { (key, acc) ->
            val display = runCatching { Path.of(acc.audioPath).fileName?.toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: acc.audioPath
            BackedUpTrackSummary(
                trackKey = key,
                audioPath = acc.audioPath,
                displayName = display,
                earliestBatchId = acc.earliestBatchId,
                earliestOriginLabel = acc.earliestOriginLabel,
                backupCount = acc.batchIds.size,
                latestBackupMs = acc.latestBackupMs
            )
        }.sortedByDescending { it.latestBackupMs }
    }

    fun findOriginalCleanLyricsForTrack(audioPath: Path): Pair<String, String>? {
        val targetKey = PathRules.normalizePathKey(audioPath.toString())
        if (targetKey.isEmpty() || !Files.isDirectory(baseDir)) return null
        val orderedBatches = listBatches().sortedBy { it.createdAtMs }
        for (batch in orderedBatches) {
            val batchDir = baseDir.resolve(batch.batchId)
            val manifestPath = batchDir.resolve("manifest.json")
            if (!Files.isRegularFile(manifestPath)) continue
            val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
            val loaded = doc.load() as? JsonLoadResult.Loaded ?: continue
            val items = loaded.value.optJSONArray("items") ?: continue
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                if (PathRules.normalizePathKey(obj.optString("audioPath")) != targetKey) continue
                if (!obj.optBoolean("existedBefore", false)) continue
                val backupFile = obj.optString("backupFile", "").takeIf { it.isNotBlank() && it != "null" }
                    ?: continue
                val candidatePath = batchDir.resolve(backupFile)
                if (!Files.isRegularFile(candidatePath)) continue
                val text = runCatching { Files.readString(candidatePath, StandardCharsets.UTF_8) }.getOrNull()
                    ?: continue
                val cls = LyricsClassifier.classify(text)
                if (cls.category == LyricsCategory.LINE_SYNCED) {
                    return batch.batchId to text
                }
            }
        }
        return null
    }

    fun restoreLatest(recycleNewSidecar: (Path) -> Unit = ::moveToRecycleBin): Result<String> = runCatching {
        val latest = listBatches().firstOrNull() ?: error("未找到可恢复的备份批次")
        restoreBatch(latest.batchId, recycleNewSidecar).getOrThrow()
    }

    fun restoreBatch(batchId: String, recycleNewSidecar: (Path) -> Unit = ::moveToRecycleBin): Result<String> = runCatching {
        val batchDir = baseDir.resolve(batchId)
        val manifestPath = batchDir.resolve("manifest.json")
        require(Files.isRegularFile(manifestPath)) { "备份批次不存在或清单缺失：$batchId" }

        val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
        val loaded = doc.load() as? JsonLoadResult.Loaded
            ?: error(doc.warning() ?: "读取备份清单失败")
        val items = loaded.value.optJSONArray("items") ?: error("备份清单格式无效")

        // 只取每个目标（路径 + 类型）在批次中的最早一次写前快照，防止多次覆写追加记录把旧值覆盖掉
        val seenTargets = HashSet<String>()
        val uniqueItems = ArrayList<JSONObject>()
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val dedupKey = "${PathRules.normalizePathKey(item.optString("targetPath"))}|${item.optString("targetType")}"
            if (seenTargets.add(dedupKey)) {
                uniqueItems += item
            }
        }

        val restoredAudioPaths = ArrayList<Path>()
        val lockedNames = ArrayList<String>()
        val failedDetails = ArrayList<String>()

        for (item in uniqueItems) {
            val audioPath = Path.of(item.getString("audioPath"))
            val res = restoreSingleManifestItem(batchDir, item, recycleNewSidecar)
            res.fold(
                onSuccess = {
                    restoredAudioPaths.add(audioPath)
                    runCatching { reloader(audioPath) }
                },
                onFailure = { err ->
                    val name = audioPath.fileName?.toString() ?: audioPath.toString()
                    val msg = err.message.orEmpty()
                    if (msg.contains("占用") || msg.contains("正在播放")) {
                        lockedNames += name
                    } else {
                        failedDetails += "$name：$msg"
                    }
                }
            )
        }

        if (restoredAudioPaths.isEmpty() && (lockedNames.isNotEmpty() || failedDetails.isNotEmpty())) {
            val reason = buildString {
                if (lockedNames.isNotEmpty()) {
                    append("${lockedNames.joinToString("、")} 正被播放占用，请先暂停或切歌后重试")
                }
                if (failedDetails.isNotEmpty()) {
                    if (isNotEmpty()) append("；")
                    append(failedDetails.first())
                }
            }
            error("无法回滚批次 $batchId：$reason")
        }

        buildString {
            append("已回滚批次 $batchId（还原 ${restoredAudioPaths.size} 项原始歌词）")
            if (lockedNames.isNotEmpty()) {
                append("，以下正被播放占用未覆盖：${lockedNames.joinToString("、")}")
            }
            if (failedDetails.isNotEmpty()) {
                append("，部分失败：${failedDetails.first()}")
            }
        }
    }

    fun restoreTrackToOriginal(
        audioPath: Path,
        recycleNewSidecar: (Path) -> Unit = ::moveToRecycleBin
    ): Result<String> = runCatching {
        val targetKey = PathRules.normalizePathKey(audioPath.toString())
        require(targetKey.isNotEmpty()) { "无效曲目路径" }
        val oldestFirst = listBatches().sortedBy { it.createdAtMs }

        var chosenBatchId: String? = null
        var chosenBatchDir: Path? = null
        var chosenItem: JSONObject? = null
        var foundLineSynced = false

        for (batch in oldestFirst) {
            val batchDir = baseDir.resolve(batch.batchId)
            val manifestPath = batchDir.resolve("manifest.json")
            if (!Files.isRegularFile(manifestPath)) continue
            val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
            val loaded = doc.load() as? JsonLoadResult.Loaded ?: continue
            val items = loaded.value.optJSONArray("items") ?: continue
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (PathRules.normalizePathKey(item.optString("audioPath")) != targetKey) continue
                val existedBefore = item.optBoolean("existedBefore", false)
                val backupFile = item.optString("backupFile", "").takeIf { it.isNotBlank() && it != "null" }
                var isLineSynced = false
                if (existedBefore && backupFile != null) {
                    val p = batchDir.resolve(backupFile)
                    if (Files.isRegularFile(p)) {
                        val content = runCatching { Files.readString(p, StandardCharsets.UTF_8) }.getOrNull()
                        if (content != null) {
                            isLineSynced = LyricsClassifier.classify(content).category == LyricsCategory.LINE_SYNCED
                        }
                    }
                }
                if (chosenItem == null || (!foundLineSynced && isLineSynced)) {
                    chosenBatchId = batch.batchId
                    chosenBatchDir = batchDir
                    chosenItem = item
                    if (isLineSynced) {
                        foundLineSynced = true
                        break
                    }
                }
            }
            if (foundLineSynced) break
        }

        val item = chosenItem ?: error("未找到该曲目的写前备份记录")
        val batchDir = chosenBatchDir!!
        restoreSingleManifestItem(batchDir, item, recycleNewSidecar).getOrThrow()
        runCatching { reloader(audioPath) }
        val name = audioPath.fileName?.toString() ?: audioPath.toString()
        "已将《$name》还原为原始歌词（来源批次 $chosenBatchId）"
    }

    fun listBatchTrackKeys(batchId: String): Set<String> {
        val batchDir = baseDir.resolve(batchId)
        val manifestPath = batchDir.resolve("manifest.json")
        if (!Files.isRegularFile(manifestPath)) return emptySet()
        val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
        val loaded = (doc.load() as? JsonLoadResult.Loaded)?.value ?: return emptySet()
        val items = loaded.optJSONArray("items") ?: return emptySet()
        val keys = LinkedHashSet<String>()
        for (i in 0 until items.length()) {
            val path = items.optJSONObject(i)?.optString("audioPath").orEmpty()
            val norm = PathRules.normalizePathKey(path)
            if (norm.isNotEmpty()) keys += norm
        }
        return keys
    }

    fun deleteBatchToRecycleBin(
        batchId: String,
        recycle: (Path) -> Unit = ::moveToRecycleBin
    ): Result<String> = runCatching {
        require(batchId.isNotBlank()) { "批次 ID 不能为空" }
        val baseNorm = baseDir.toAbsolutePath().normalize()
        val batchDir = baseNorm.resolve(batchId).normalize()
        require(batchDir.startsWith(baseNorm) && batchDir != baseNorm) { "非法备份批次路径：$batchId" }
        require(Files.isDirectory(batchDir)) { "备份批次不存在：$batchId" }
        recycle(batchDir)
        "已将备份批次 $batchId 移入系统回收站"
    }

    private fun restoreSingleManifestItem(
        batchDir: Path,
        item: JSONObject,
        recycleNewSidecar: (Path) -> Unit
    ): Result<Unit> = runCatching {
        val targetType = item.getString("targetType")
        val audioPath = Path.of(item.getString("audioPath"))
        val targetPath = Path.of(item.getString("targetPath"))
        val existedBefore = item.getBoolean("existedBefore")
        val backupFile = item.optString("backupFile", "").takeIf { it.isNotBlank() && it != "null" }

        if (targetType == "embedded") {
            val content = if (existedBefore && backupFile != null) {
                val backupPath = batchDir.resolve(backupFile)
                require(Files.isRegularFile(backupPath)) { "备份文件缺失：$backupFile" }
                Files.readString(backupPath, StandardCharsets.UTF_8)
            } else {
                ""
            }
            embeddedWriter(audioPath, content).getOrThrow()
        } else {
            if (existedBefore && backupFile != null) {
                val backupPath = batchDir.resolve(backupFile)
                require(Files.isRegularFile(backupPath)) { "备份文件缺失：$backupFile" }
                val original = Files.readString(backupPath, StandardCharsets.UTF_8)
                sidecarWriter(targetPath, original).getOrThrow()
            } else if (Files.exists(targetPath)) {
                recycleNewSidecar(targetPath)
            }
        }
    }

    private fun findExistingManifestRecord(
        batchDir: Path,
        batchId: String,
        targetPath: Path,
        targetType: String
    ): BackupActionRecord? {
        val manifestPath = batchDir.resolve("manifest.json")
        if (!Files.isRegularFile(manifestPath)) return null
        val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
        val loaded = (doc.load() as? JsonLoadResult.Loaded)?.value ?: return null
        val items = loaded.optJSONArray("items") ?: return null
        val normTarget = PathRules.normalizePathKey(targetPath.toString())
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            if (PathRules.normalizePathKey(obj.optString("targetPath")) == normTarget &&
                obj.optString("targetType") == targetType
            ) {
                return BackupActionRecord(
                    batchId = batchId,
                    audioPath = obj.optString("audioPath"),
                    formatLabel = obj.optString("formatLabel"),
                    targetType = targetType,
                    targetPath = obj.optString("targetPath"),
                    existedBefore = obj.optBoolean("existedBefore", false),
                    backupFile = obj.optString("backupFile", "").takeIf { it.isNotBlank() && it != "null" }
                )
            }
        }
        return null
    }

    private fun appendRecordToManifest(batchDir: Path, batchId: String, record: BackupActionRecord) {
        val manifestPath = batchDir.resolve("manifest.json")
        val doc = VersionedJsonDocument(manifestPath, maximumVersion = 1)
        val existing = (doc.load() as? JsonLoadResult.Loaded)?.value
        val items = existing?.optJSONArray("items") ?: JSONArray()
        items.put(
            JSONObject()
                .put("audioPath", record.audioPath)
                .put("formatLabel", record.formatLabel)
                .put("targetType", record.targetType)
                .put("targetPath", record.targetPath)
                .put("existedBefore", record.existedBefore)
                .put("backupFile", record.backupFile ?: JSONObject.NULL)
        )
        val manifest = JSONObject()
            .put("schemaVersion", 1)
            .put("batchId", batchId)
            .put("createdAt", existing?.optLong("createdAt", System.currentTimeMillis()) ?: System.currentTimeMillis())
            .put("items", items)
        doc.write(manifest)
    }

    private fun shortHash(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(it) }

    companion object {
        fun moveToRecycleBin(path: Path) {
            val desktop = java.awt.Desktop.getDesktop()
            check(desktop.isSupported(java.awt.Desktop.Action.MOVE_TO_TRASH)) {
                "系统未提供回收站能力，未删除新生成的歌词文件"
            }
            check(desktop.moveToTrash(path.toFile())) {
                "移动文件到回收站失败：$path"
            }
        }
    }
}
