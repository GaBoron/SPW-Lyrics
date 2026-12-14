@file:OptIn(UnstableSaltUiApi::class)

package com.spw.lyrics.timing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.ItemOuterTitle
import com.moriafly.salt.ui.ItemSwitcher
import com.moriafly.salt.ui.ItemTip
import com.moriafly.salt.ui.RoundedColumn
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.lazy.LazyColumn
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun TimingEngineTab(
    controller: TimingUiController,
    palette: TimingPalette,
    onOpenSettings: () -> Unit
) {
    val health = controller.workerHealth
    val companion = controller.companionStatus
    val backups = controller.backupBatches
    val backedUpTracks = controller.backedUpTracks
    val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. 本地 AI 对齐引擎与双向同步设置（严格遵循 SaltUI 3.1.0 ItemOuterTitle + RoundedColumn 层级）
        item(key = "engine-section") {
            Column(modifier = Modifier.fillMaxWidth()) {
                ItemOuterTitle(text = "本地 AI 对齐引擎")
                RoundedColumn(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val badgeFg = when {
                                    controller.isStartingWorker -> SaltTheme.colors.highlight
                                    health.online -> SaltTheme.colors.success
                                    else -> SaltTheme.colors.subText
                                }
                                val badgeText = when {
                                    controller.isStartingWorker -> "唤醒中"
                                    health.online -> "引擎在线 · ${health.device}"
                                    else -> "引擎离线"
                                }
                                TimingBadgePill(
                                    text = badgeText,
                                    fg = badgeFg,
                                    bg = badgeFg.copy(alpha = 0.14f),
                                    fontFamily = palette.fontFamily
                                )
                                if (health.online && health.version.isNotBlank()) {
                                    Text(
                                        text = "v${health.version}",
                                        style = SaltTheme.textStyles.sub,
                                        color = SaltTheme.colors.subText
                                    )
                                }
                            }
                            val hfaCached = controller.modelCatalog?.items?.any { it.id == "hfa_singing" && it.downloaded } == true
                            val modelLabel = when (controller.alignmentSettings.modelVariant.lowercase()) {
                                "hfa_singing" -> "歌声专用版 (HubertFA)"
                                "q4f16" -> "轻量版 (Q4F16)"
                                "int8" -> "均衡版 (INT8)"
                                "fp16" -> "高精度版 (FP16)"
                                "fp32" -> "旗舰全精度 (FP32)"
                                else -> if (hfaCached) "自动推荐（优先歌声专用 HubertFA）" else "自动按显存推荐"
                            }
                            Text(
                                text = "对齐模型：$modelLabel · 默认导出：${controller.exportFormatOption.displayName}",
                                style = SaltTheme.textStyles.sub,
                                color = SaltTheme.colors.subText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TimingSoftAccentButton(
                                text = "模型下载管理",
                                palette = palette,
                                primary = true,
                                enabled = !controller.isStartingWorker,
                                onClick = { controller.openModelManagerDialog() }
                            )
                            TimingGhostButton(
                                text = "唤醒 / 检测",
                                palette = palette,
                                enabled = !controller.isStartingWorker,
                                onClick = { controller.ensureWorkerReadyAsync(reportFailure = true) }
                            )
                            TimingGhostButton(
                                text = "重启引擎",
                                palette = palette,
                                enabled = !controller.batchState.isRunning && !controller.isStartingWorker,
                                onClick = { controller.restartWorkerAsync() }
                            )
                        }
                    }
                    ItemDivider()
                    ItemSwitcher(
                        state = controller.alignmentSettings.vocalSeparation,
                        onChange = { controller.setVocalSeparation(it) },
                        text = "开启人声分离（MDX）",
                        sub = "对齐前提取纯人声，提升重伴奏/流行/摇滚曲目精度（与插件设置同步）"
                    )
                    ItemSwitcher(
                        state = controller.alignmentSettings.globalOffset,
                        onChange = { controller.setGlobalOffset(it) },
                        text = "自动校准全局时间偏移（±5s）",
                        sub = "修正原逐行歌词前奏偏差（与插件设置同步）"
                    )
                    ItemSwitcher(
                        state = controller.batchState.autoSaveHighConfidence,
                        onChange = { controller.setAutoSaveHighConfidence(it) },
                        text = "高置信度自动保存（≥85分）",
                        sub = "关闭时先暂存草稿供试听复核（与「质检与保存」及插件设置同步）"
                    )
                    ItemDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TimingGhostButton(
                            text = "修改导出格式",
                            palette = palette,
                            onClick = onOpenSettings
                        )
                        TimingGhostButton(
                            text = "导出诊断日志",
                            palette = palette,
                            onClick = { LyricsTimingPlugin.exportLogs() }
                        )
                    }
                }
            }
        }

        // 2. SPW-Lyrics 官方 JMX 联动
        item(key = "companion-section") {
            Column(modifier = Modifier.fillMaxWidth()) {
                ItemOuterTitle(text = "SPW-Lyrics 生态联动")
                RoundedColumn(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        val desc = if (!companion.detected) {
                            "未检测到运行中的 SPW-Lyrics 当前曲目会话（可随时刷新检测）"
                        } else {
                            "已连接 · 当前：${companion.trackArtist} - ${companion.trackTitle} · 来源 ${companion.sourceName.ifBlank { companion.format }}"
                        }
                        Text(
                            text = desc,
                            style = SaltTheme.textStyles.sub,
                            color = SaltTheme.colors.subText,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        TimingGhostButton(
                            text = "刷新状态",
                            palette = palette,
                            onClick = { controller.refreshEngineAndBackups() }
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TimingGhostButton(
                            text = "打开 SPW-Lyrics 搜词",
                            palette = palette,
                            enabled = companion.detected,
                            onClick = { controller.openSpwLyricsSearch() }
                        )
                        TimingSoftAccentButton(
                            text = "接力对齐当前在线逐行歌词",
                            palette = palette,
                            enabled = companion.hasRelayableLineLyrics,
                            primary = companion.hasRelayableLineLyrics,
                            onClick = { controller.relaySpwLyricsCurrentTrack() }
                        )
                    }
                }
            }
        }

        // 3. 按曲目还原原始歌词 + 写前备份批次历史
        if (backedUpTracks.isNotEmpty()) {
            item(key = "track-restore-section") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ItemOuterTitle(text = "按曲目还原原始歌词（共 ${backedUpTracks.size} 首）")
                    RoundedColumn(modifier = Modifier.fillMaxWidth()) {
                        backedUpTracks.forEachIndexed { idx, trackBackup ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = trackBackup.displayName,
                                            color = SaltTheme.colors.text,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            fontFamily = palette.fontFamily,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        val isLineSynced = trackBackup.earliestOriginLabel == "原始逐行"
                                        val tagColor = if (isLineSynced) SaltTheme.colors.success else palette.textSecondary
                                        TimingBadgePill(
                                            text = trackBackup.earliestOriginLabel,
                                            fg = tagColor,
                                            bg = tagColor.copy(alpha = 0.14f),
                                            fontFamily = palette.fontFamily
                                        )
                                    }
                                    val timeLabel = if (trackBackup.latestBackupMs > 0L) {
                                        dateFmt.format(Date(trackBackup.latestBackupMs))
                                    } else {
                                        trackBackup.earliestBatchId
                                    }
                                    Text(
                                        text = "最早备份：${trackBackup.earliestBatchId} · 共 ${trackBackup.backupCount} 批 · 最近 $timeLabel",
                                        style = SaltTheme.textStyles.sub,
                                        color = SaltTheme.colors.subText,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                TimingGhostButton(
                                    text = "还原原始歌词",
                                    palette = palette,
                                    onClick = { controller.restoreTrackToOriginal(trackBackup.audioPath) }
                                )
                            }
                            if (idx < backedUpTracks.lastIndex) {
                                ItemDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                }
            }
        }

        item(key = "backups-section") {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    ItemOuterTitle(text = "写前备份批次（共 ${backups.size} 批）")
                    TimingGhostButton(
                        text = "刷新备份列表",
                        palette = palette,
                        onClick = { controller.refreshEngineAndBackups() }
                    )
                }
                RoundedColumn(modifier = Modifier.fillMaxWidth()) {
                    if (backups.isEmpty()) {
                        ItemTip(text = "暂无写前备份记录。每次写入或覆盖歌词前，都会自动备份到 ~/.spw-lyrics-timing/backups/")
                    } else {
                        backups.forEachIndexed { idx, batch ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = batch.previewLabel,
                                        color = SaltTheme.colors.text,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        fontFamily = palette.fontFamily,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val timeLabel = if (batch.createdAtMs > 0L) dateFmt.format(Date(batch.createdAtMs)) else batch.batchId
                                    Text(
                                        text = "批次 ${batch.batchId} · $timeLabel · ${batch.itemCount} 首",
                                        style = SaltTheme.textStyles.sub,
                                        color = SaltTheme.colors.subText,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                TimingGhostButton(
                                    text = "回滚此批",
                                    palette = palette,
                                    onClick = { controller.restoreBackupBatch(batch.batchId) }
                                )
                                TimingGhostButton(
                                    text = "清理",
                                    palette = palette,
                                    onClick = { controller.deleteBackupBatch(batch.batchId) }
                                )
                            }
                            if (idx < backups.lastIndex) {
                                ItemDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
