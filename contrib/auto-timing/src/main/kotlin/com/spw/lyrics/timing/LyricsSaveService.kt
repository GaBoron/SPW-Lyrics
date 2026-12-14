package com.spw.lyrics.timing

import java.nio.file.Files
import java.nio.file.Path

internal data class PriorityConflict(
    val conflictingPath: Path,
    val conflictingOrigin: LyricsOrigin,
    val writtenOrigin: LyricsOrigin,
    val message: String
)

internal data class SaveOutcome(
    val deferred: Boolean,
    val message: String,
    val conflict: PriorityConflict? = null,
    val batchId: String? = null
)

/**
 * 多格式安全落盘服务（纯 JVM，无 Compose/Swing 依赖）。
 * 覆盖 5 道防线：写前备份、内嵌双校验/外挂原子写入、播放占用 Deferred Commit、SPW 检索顺序冲突探测、热重载触发。
 */
internal class LyricsSaveService(
    private val backupService: LyricsBackupService = LyricsBackupService(),
    private val writeAccessChecker: (Path) -> Boolean = SpwLyricsTagBridge::isWriteAccessAvailable,
    private val embeddedWriter: (Path, String) -> Result<String> = SpwLyricsTagBridge::writeEmbeddedLyricsSafe,
    private val sidecarWriter: (Path, String) -> Result<Path> = SpwLyricsTagBridge::writeSidecarFileAtomic,
    private val reloader: (Path) -> ReloadOutcome = SpwLyricsReloadBridge::reloadIfCurrentlyPlaying
) {
    fun detectPriorityConflict(
        audioPath: Path,
        writtenFormat: LyricsExportFormat,
        retrievalOrder: List<LyricsOrigin>
    ): PriorityConflict? {
        val writtenOrigin = when (writtenFormat) {
            LyricsExportFormat.SPL -> LyricsOrigin.SPL
            LyricsExportFormat.ENHANCED_LRC_ANGLE, LyricsExportFormat.ENHANCED_LRC_BRACKET -> LyricsOrigin.LRC
            LyricsExportFormat.EMBEDDED_SPL, LyricsExportFormat.EMBEDDED_LRC, LyricsExportFormat.EMBEDDED_TTML -> LyricsOrigin.EMBEDDED
            LyricsExportFormat.TTML -> return null
        }
        val writtenIdx = retrievalOrder.indexOf(writtenOrigin)
        if (writtenIdx <= 0) return null

        for (idx in 0 until writtenIdx) {
            val higher = retrievalOrder[idx]
            val candidatePath = when (higher) {
                LyricsOrigin.SPL -> PathRules.siblingWithExtension(audioPath, "spl")
                LyricsOrigin.LRC -> PathRules.siblingWithExtension(audioPath, "lrc")
                LyricsOrigin.EMBEDDED -> null
            } ?: continue

            if (Files.isRegularFile(candidatePath)) {
                return PriorityConflict(
                    conflictingPath = candidatePath,
                    conflictingOrigin = higher,
                    writtenOrigin = writtenOrigin,
                    message = "同目录存在更高优先级的 ${higher.displayName}，按 SPW 当前顺序会覆盖刚写入的 ${writtenOrigin.displayName}"
                )
            }
        }
        return null
    }

    fun saveAlignedTrack(
        audioPath: Path,
        alignedDoc: AlignedLyricsDocument,
        format: LyricsExportFormat,
        retrievalOrder: List<LyricsOrigin>,
        batchId: String? = null
    ): Result<SaveOutcome> = runCatching {
        val emitted = LyricsFormatters.emit(alignedDoc, format)
        val isEmbedded = format.isEmbedded
        val targetPath = format.extension?.let { PathRules.siblingWithExtension(audioPath, it) } ?: audioPath

        if (isEmbedded && !writeAccessChecker(audioPath)) {
            return@runCatching SaveOutcome(
                deferred = true,
                message = "音频正被播放占用，已进入「待切歌提交」队列，切歌后自动安全写入"
            )
        }

        val backupRecord = backupService.backupBeforeWrite(
            audioPath = audioPath,
            format = format,
            targetPath = targetPath,
            batchId = batchId
        ).getOrThrow()

        val writeSummary = if (isEmbedded) {
            embeddedWriter(audioPath, emitted).getOrThrow()
        } else {
            val savedPath = sidecarWriter(targetPath, emitted).getOrThrow()
            "已写入 ${savedPath.fileName}"
        }

        val reload = reloader(audioPath)
        val conflict = detectPriorityConflict(audioPath, format, retrievalOrder)
        val fullMsg = if (reload.triggered) "$writeSummary · ${reload.message}" else writeSummary
        SaveOutcome(
            deferred = false,
            message = fullMsg,
            conflict = conflict,
            batchId = backupRecord.batchId
        )
    }
}
