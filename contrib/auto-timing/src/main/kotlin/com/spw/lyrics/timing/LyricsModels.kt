package com.spw.lyrics.timing

/** 歌词来源类型，映射 SPW 宿主 LyricsRetrievalOrder 枚举项。 */
internal enum class LyricsOrigin(val displayName: String) {
    SPL("外挂 .spl"),
    LRC("外挂 .lrc"),
    EMBEDDED("内嵌标签")
}

/** 曲库歌词 5 分类。 */
internal enum class LyricsCategory(val displayName: String) {
    WORD_SYNCED("已逐字"),
    LINE_SYNCED("逐行待对齐"),
    UNSYNCED_TEXT("纯文本无轴"),
    INSTRUMENTAL("纯音乐"),
    NO_LYRICS("无歌词")
}

/** 单一来源（.spl / .lrc / 内嵌）的探测详情。 */
internal data class SourceLyricsProbe(
    val origin: LyricsOrigin,
    val category: LyricsCategory,
    val singingLineCount: Int,
    val wordSyncedLineCount: Int,
    val sourcePath: String,
    val charsetName: String,
    val previewSnippet: String
)

internal data class LibraryTrackInfo(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val rawPath: String,
    val durationMs: Long
)

internal data class TrackLyricsScanResult(
    val track: LibraryTrackInfo,
    val localPath: String,
    val extension: String,
    val isLocalWritable: Boolean,
    val unwritableReason: String?,
    val effectiveOrigin: LyricsOrigin?,
    val effectiveCategory: LyricsCategory,
    val probes: List<SourceLyricsProbe>,
    val scannedAtEpochMs: Long
)

/** 对齐后的单个字/词单元。 */
internal data class WordCell(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

/** 对齐后的单行歌词（保留原行内词元与同行译文/罗马音）。 */
internal data class AlignedLyricsLine(
    val startMs: Long,
    val endMs: Long,
    val cells: List<WordCell>,
    val translations: List<String> = emptyList(),
    val romanizations: List<String> = emptyList(),
    val confidence: Float = 100f,
    val isMetadataLine: Boolean = false
) {
    val plainText: String
        get() = cells.joinToString(separator = "") { it.text }
}

/** 统一歌词内部表示（IR），作为批量对齐输出与多格式落盘的单一数据源。 */
internal data class AlignedLyricsDocument(
    val headers: Map<String, String> = linkedMapOf(),
    val lines: List<AlignedLyricsLine>,
    val overallConfidence: Float = 100f,
    val engineInfo: String = ""
)

internal enum class TimestampPrecision {
    CENTIS,
    MILLIS
}

internal data class AlignmentSettings(
    val vocalSeparation: Boolean = true,
    val globalOffset: Boolean = true,
    val modelVariant: String = "auto"
)

internal enum class LyricsExportFormat(val label: String, val extension: String?) {
    SPL("外挂 .spl", "spl"),
    ENHANCED_LRC_ANGLE("增强 .lrc (<>)", "lrc"),
    ENHANCED_LRC_BRACKET("增强 .lrc ([])", "lrc"),
    EMBEDDED_SPL("内嵌逐字 (SPL)", null),
    EMBEDDED_LRC("内嵌逐字 (增强LRC)", null),
    EMBEDDED_TTML("内嵌逐字 (TTML)", null),
    TTML("AMLL .ttml", "ttml");

    val isEmbedded: Boolean
        get() = this == EMBEDDED_SPL || this == EMBEDDED_LRC || this == EMBEDDED_TTML
}

internal enum class ExportFormatOption(val prefValue: String, val displayName: String) {
    IN_PLACE("IN_PLACE", "原位升级"),
    SPL("SPL", "外挂 .spl"),
    ENHANCED_LRC_ANGLE("ENHANCED_LRC_ANGLE", "增强 .lrc (<>)"),
    ENHANCED_LRC_BRACKET("ENHANCED_LRC_BRACKET", "增强 .lrc ([])"),
    EMBEDDED_SPL("EMBEDDED_SPL", "内嵌逐字 (SPL)"),
    EMBEDDED_LRC("EMBEDDED_LRC", "内嵌逐字 (LRC)"),
    EMBEDDED_TTML("EMBEDDED_TTML", "内嵌逐字 (TTML)"),
    TTML("TTML", "AMLL .ttml");

    fun resolveFormat(effectiveOrigin: LyricsOrigin?): LyricsExportFormat = when (this) {
        IN_PLACE -> when (effectiveOrigin) {
            LyricsOrigin.SPL -> LyricsExportFormat.SPL
            LyricsOrigin.LRC -> LyricsExportFormat.ENHANCED_LRC_ANGLE
            LyricsOrigin.EMBEDDED -> LyricsExportFormat.EMBEDDED_SPL
            null -> LyricsExportFormat.SPL
        }
        SPL -> LyricsExportFormat.SPL
        ENHANCED_LRC_ANGLE -> LyricsExportFormat.ENHANCED_LRC_ANGLE
        ENHANCED_LRC_BRACKET -> LyricsExportFormat.ENHANCED_LRC_BRACKET
        EMBEDDED_SPL -> LyricsExportFormat.EMBEDDED_SPL
        EMBEDDED_LRC -> LyricsExportFormat.EMBEDDED_LRC
        EMBEDDED_TTML -> LyricsExportFormat.EMBEDDED_TTML
        TTML -> LyricsExportFormat.TTML
    }

    companion object {
        fun fromPrefValue(raw: String?): ExportFormatOption =
            entries.firstOrNull { it.prefValue.equals(raw?.trim(), ignoreCase = true) } ?: IN_PLACE
    }
}

internal enum class WorkbenchTab(val label: String) {
    QUEUE("扫描与批量"),
    REVIEW("质检与保存"),
    ENGINE("引擎与备份")
}

internal enum class ScanScopeType(val label: String) {
    ALL_LIBRARY("全曲库"),
    PLAYLIST("SPW 歌单"),
    FOLDER("本地文件夹"),
    CURRENT_QUEUE("当前队列")
}

internal enum class BatchItemStatus(val label: String) {
    QUEUED("排队中"),
    RUNNING("对齐中"),
    DRAFT_READY("待审草稿"),
    SAVED("已保存"),
    DEFERRED_SAVE("待切歌提交"),
    FAILED("失败"),
    CANCELLED("已取消")
}

internal enum class ConfidenceBucket(val label: String) {
    HIGH("高置信 ≥85"),
    REVIEW("建议复核 60~85"),
    LOW_OR_FAILED("异常 / 失败 <60")
}

internal data class BatchTrackItem(
    val trackKey: String,
    val audioPath: String,
    val trackId: String,
    val title: String,
    val artist: String,
    val effectiveOrigin: LyricsOrigin?,
    val status: BatchItemStatus,
    val stageText: String = "",
    val progressPct: Int = 0,
    val overallConfidence: Float = 0f,
    val engineInfo: String = "",
    val userOffsetMs: Long = 0L,
    val errorMessage: String? = null,
    val savedMessage: String? = null,
    val conflictMessage: String? = null,
    val conflictSidecarPath: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val deferredFormat: LyricsExportFormat? = null
) {
    fun confidenceBucket(): ConfidenceBucket = when {
        status == BatchItemStatus.FAILED || status == BatchItemStatus.CANCELLED || overallConfidence < 60f ->
            ConfidenceBucket.LOW_OR_FAILED
        overallConfidence >= 85f -> ConfidenceBucket.HIGH
        else -> ConfidenceBucket.REVIEW
    }
}

internal data class StoredDraft(
    val trackKey: String,
    val audioPath: String,
    val title: String,
    val artist: String,
    val effectiveOrigin: LyricsOrigin?,
    val document: AlignedLyricsDocument,
    val userOffsetMs: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis()
)

internal fun shiftDocumentTimestamps(doc: AlignedLyricsDocument, offsetMs: Long): AlignedLyricsDocument {
    if (offsetMs == 0L) return doc
    val shiftedLines = doc.lines.map { line ->
        if (line.isMetadataLine) {
            line
        } else {
            val lineStart = (line.startMs + offsetMs).coerceAtLeast(0L)
            val shiftedCells = line.cells.map { cell ->
                val cs = (cell.startMs + offsetMs).coerceAtLeast(0L)
                val ce = (cell.endMs + offsetMs).coerceAtLeast(cs)
                WordCell(cs, ce, cell.text)
            }
            val lineEnd = maxOf((line.endMs + offsetMs).coerceAtLeast(lineStart), shiftedCells.lastOrNull()?.endMs ?: lineStart)
            line.copy(startMs = lineStart, endMs = lineEnd, cells = shiftedCells)
        }
    }
    return LyricsFormatters.sanitizeMonotonic(doc.copy(lines = shiftedLines))
}
