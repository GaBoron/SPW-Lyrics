package com.spw.lyrics.timing

import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Path

internal data class PersistedBatchState(
    val batchId: String,
    val autoSaveHighConfidence: Boolean,
    val items: List<BatchTrackItem>,
    val warning: String? = null
)

/**
 * 持久化批量队列进度（~/.spw-lyrics-timing/batch_jobs.json）。
 * 重新加载时自动将中断的 RUNNING 项归一化为 QUEUED 以便断点续跑；
 * 若文件损坏或版本高于支持上限，保留原文件不覆盖并上抛警告。
 */
internal class BatchJobStore(
    private val file: Path = TimingLog.dataDir().resolve("batch_jobs.json")
) {
    private val ioLock = Any()

    fun load(): PersistedBatchState = synchronized(ioLock) {
        val doc = VersionedJsonDocument(file, maximumVersion = 1)
        when (val res = doc.load()) {
            JsonLoadResult.Missing -> PersistedBatchState(
                batchId = "",
                autoSaveHighConfidence = false,
                items = emptyList()
            )
            is JsonLoadResult.Loaded -> {
                val obj = res.value
                val arr = obj.optJSONArray("items") ?: JSONArray()
                val items = ArrayList<BatchTrackItem>(arr.length())
                for (i in 0 until arr.length()) {
                    val itemObj = arr.optJSONObject(i) ?: continue
                    val rawStatus = itemObj.optString("status", BatchItemStatus.QUEUED.name)
                    val parsedStatus = BatchItemStatus.entries.firstOrNull { it.name == rawStatus }
                        ?: BatchItemStatus.QUEUED
                    // 只有内嵌写入会因播放占用而延期。旧队列未记录格式时，保留草稿让用户重新确认。
                    val deferredFormat = if (parsedStatus == BatchItemStatus.DEFERRED_SAVE) {
                        val name = itemObj.optString("deferredFormat")
                        LyricsExportFormat.entries.firstOrNull { it.isEmbedded && it.name == name }
                    } else null
                    val missingFormat = parsedStatus == BatchItemStatus.DEFERRED_SAVE && deferredFormat == null
                    val normalizedStatus = when {
                        parsedStatus == BatchItemStatus.RUNNING -> BatchItemStatus.QUEUED
                        missingFormat -> BatchItemStatus.DRAFT_READY
                        else -> parsedStatus
                    }
                    val originName = itemObj.optString("effectiveOrigin", "")
                        .takeIf { it.isNotBlank() && it != "null" }
                    val origin = originName?.let { n -> LyricsOrigin.entries.firstOrNull { it.name == n } }

                    items += BatchTrackItem(
                        trackKey = itemObj.optString("trackKey", ""),
                        audioPath = itemObj.optString("audioPath", ""),
                        trackId = itemObj.optString("trackId", ""),
                        title = itemObj.optString("title", ""),
                        artist = itemObj.optString("artist", ""),
                        effectiveOrigin = origin,
                        status = normalizedStatus,
                        deferredFormat = deferredFormat,
                        stageText = when {
                            normalizedStatus == BatchItemStatus.QUEUED -> "等待续跑"
                            missingFormat -> "草稿待复核"
                            else -> itemObj.optString("stageText", "")
                        },
                        progressPct = if (normalizedStatus == BatchItemStatus.QUEUED) 0 else itemObj.optInt("progressPct", 0),
                        overallConfidence = itemObj.optDouble("overallConfidence", 0.0).toFloat(),
                        engineInfo = itemObj.optString("engineInfo", ""),
                        userOffsetMs = itemObj.optLong("userOffsetMs", 0L),
                        errorMessage = if (missingFormat) "原保存格式未知，请重新选择格式并保存"
                            else itemObj.optString("errorMessage", "").takeIf { it.isNotBlank() && it != "null" },
                        savedMessage = itemObj.optString("savedMessage", "").takeIf { !missingFormat && it.isNotBlank() && it != "null" },
                        conflictMessage = itemObj.optString("conflictMessage", "").takeIf { it.isNotBlank() && it != "null" },
                        conflictSidecarPath = itemObj.optString("conflictSidecarPath", "").takeIf { it.isNotBlank() && it != "null" },
                        updatedAtMs = itemObj.optLong("updatedAtMs", 0L)
                    )
                }
                PersistedBatchState(
                    batchId = obj.optString("batchId", ""),
                    autoSaveHighConfidence = obj.optBoolean("autoSaveHighConfidence", false),
                    items = items.filter { it.trackKey.isNotBlank() && it.audioPath.isNotBlank() }
                )
            }
            else -> PersistedBatchState(
                batchId = "",
                autoSaveHighConfidence = false,
                items = emptyList(),
                warning = doc.warning() ?: "读取批处理队列文件失败，已保留原件"
            )
        }
    }

    fun save(batchId: String, autoSaveHighConfidence: Boolean, items: List<BatchTrackItem>): Result<Unit> = runCatching {
        synchronized(ioLock) {
            val arr = JSONArray()
            for (item in items) {
                arr.put(
                    JSONObject()
                        .put("trackKey", item.trackKey)
                        .put("audioPath", item.audioPath)
                        .put("trackId", item.trackId)
                        .put("title", item.title)
                        .put("artist", item.artist)
                        .put("effectiveOrigin", item.effectiveOrigin?.name ?: JSONObject.NULL)
                        .put("status", item.status.name)
                        .put("deferredFormat", item.deferredFormat?.name)
                        .put("stageText", item.stageText)
                        .put("progressPct", item.progressPct)
                        .put("overallConfidence", item.overallConfidence.toDouble())
                        .put("engineInfo", item.engineInfo)
                        .put("userOffsetMs", item.userOffsetMs)
                        .put("errorMessage", item.errorMessage ?: JSONObject.NULL)
                        .put("savedMessage", item.savedMessage ?: JSONObject.NULL)
                        .put("conflictMessage", item.conflictMessage ?: JSONObject.NULL)
                        .put("conflictSidecarPath", item.conflictSidecarPath ?: JSONObject.NULL)
                        .put("updatedAtMs", item.updatedAtMs)
                )
            }
            val root = JSONObject()
                .put("schemaVersion", 1)
                .put("batchId", batchId)
                .put("autoSaveHighConfidence", autoSaveHighConfidence)
                .put("items", arr)
            VersionedJsonDocument(file, maximumVersion = 1).write(root)
        }
    }
}
