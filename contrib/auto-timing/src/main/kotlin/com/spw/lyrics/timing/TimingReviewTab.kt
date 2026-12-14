@file:OptIn(UnstableSaltUiApi::class)

package com.spw.lyrics.timing

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.Card
import com.moriafly.salt.ui.CardDefaults
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Switcher
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.itemsIndexed
import com.moriafly.salt.ui.lazy.rememberLazyListState
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun TimingReviewTab(
    controller: TimingUiController,
    palette: TimingPalette
) {
    val batchState = controller.batchState
    val bucketFilter = controller.reviewBucketFilter
    val allItems = batchState.items
    val previewKey = controller.activePreviewTrackKey

    val bucketCounts = remember(allItems) {
        ConfidenceBucket.entries.associateWith { b -> allItems.count { it.confidenceBucket() == b } }
    }
    val filtered = remember(allItems, bucketFilter) {
        if (bucketFilter == null) allItems else allItems.filter { it.confidenceBucket() == bucketFilter }
    }
    val highDraftCount = remember(allItems) {
        allItems.count { it.status == BatchItemStatus.DRAFT_READY && it.confidenceBucket() == ConfidenceBucket.HIGH }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 置信度分组筛选 + SaltUI 原生 Switcher + 批量保存高置信
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TimingFilterChip(
                text = "全部 (${allItems.size})",
                selected = bucketFilter == null,
                palette = palette,
                onClick = { controller.updateReviewBucketFilter(null) }
            )
            ConfidenceBucket.entries.forEach { bucket ->
                TimingFilterChip(
                    text = "${bucket.label} (${bucketCounts[bucket] ?: 0})",
                    selected = bucketFilter == bucket,
                    palette = palette,
                    onClick = { controller.updateReviewBucketFilter(if (bucketFilter == bucket) null else bucket) }
                )
            }
            Row(
                modifier = Modifier.padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "高置信自动保存",
                    color = SaltTheme.colors.text,
                    fontSize = 12.sp,
                    fontFamily = palette.fontFamily,
                    maxLines = 1
                )
                Switcher(
                    state = batchState.autoSaveHighConfidence,
                    onChange = { controller.setAutoSaveHighConfidence(it) }
                )
            }
            if (highDraftCount > 0) {
                TimingSoftAccentButton(
                    text = "一键保存高置信 ($highDraftCount)",
                    palette = palette,
                    primary = true,
                    onClick = { controller.saveAllHighConfidenceDrafts() }
                )
            }
            if (batchState.deferredCount > 0) {
                TimingSoftAccentButton(
                    text = "尝试提交待切歌 (${batchState.deferredCount})",
                    palette = palette,
                    onClick = { controller.flushDeferredCommitsNow() }
                )
            }
            if (allItems.isNotEmpty() && !batchState.isRunning) {
                TimingGhostButton(
                    text = "清空列表",
                    palette = palette,
                    onClick = { controller.clearBatch() }
                )
            }
        }

        val previewDraft = controller.activePreviewDraft
        if (previewDraft != null && previewKey == previewDraft.trackKey) {
            LiveKaraokePreviewCard(
                draft = previewDraft,
                positionMs = controller.previewPositionMs,
                isPlaying = controller.previewIsPlaying,
                hostInjected = controller.previewHostInjected,
                palette = palette,
                controller = controller
            )
        }

        Card(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            shape = CardDefaults.shape,
            color = CardDefaults.color,
            border = CardDefaults.border
        ) {
            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (allItems.isEmpty()) "尚无批量打轴记录，请先在「扫描与批量」页勾选曲目启动打轴" else "当前分类下暂无记录",
                        color = palette.textMuted,
                        fontSize = 13.sp,
                        fontFamily = palette.fontFamily
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    itemsIndexed(
                        items = filtered,
                        key = { _, item -> item.trackKey }
                    ) { index, item ->
                        ReviewTrackRow(
                            item = item,
                            isPreviewing = previewKey == item.trackKey,
                            isBatchRunning = batchState.isRunning,
                            palette = palette,
                            onTogglePreview = { controller.togglePreviewDraft(item.trackKey) },
                            onOffsetNudge = { delta -> controller.nudgeDraftOffset(item.trackKey, delta) },
                            onSave = { controller.saveSingleDraft(item.trackKey) },
                            onRetry = { controller.retryBatchItem(item.trackKey) },
                            onArchiveConflict = { controller.archiveConflictSidecar(item.trackKey) }
                        )
                        if (index < filtered.lastIndex) {
                            ItemDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewTrackRow(
    item: BatchTrackItem,
    isPreviewing: Boolean,
    isBatchRunning: Boolean,
    palette: TimingPalette,
    onTogglePreview: () -> Unit,
    onOffsetNudge: (Long) -> Unit,
    onSave: () -> Unit,
    onRetry: () -> Unit,
    onArchiveConflict: () -> Unit
) {
    val displayTitle = remember(item.artist, item.title) {
        val artist = item.artist.trim()
        val title = item.title.trim().ifEmpty { "(未知曲名)" }
        if (artist.isNotEmpty()) "$artist - $title" else title
    }
    val hasDraft = item.status == BatchItemStatus.DRAFT_READY ||
        item.status == BatchItemStatus.SAVED ||
        item.status == BatchItemStatus.DEFERRED_SAVE

    val confColor = when (item.confidenceBucket()) {
        ConfidenceBucket.HIGH -> SaltTheme.colors.success
        ConfidenceBucket.REVIEW -> SaltTheme.colors.warning
        ConfidenceBucket.LOW_OR_FAILED -> SaltTheme.colors.error
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isPreviewing) palette.accentSoft else Color.Transparent)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = displayTitle,
                color = palette.textPrimary,
                fontSize = 14.sp,
                fontWeight = if (isPreviewing) FontWeight.Medium else FontWeight.Normal,
                fontFamily = palette.fontFamily,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            if (item.overallConfidence > 0f) {
                TimingBadgePill(
                    text = "${item.overallConfidence.roundToInt()}分",
                    fg = confColor,
                    bg = confColor.copy(alpha = 0.14f),
                    fontFamily = palette.fontFamily
                )
            }
            if (item.userOffsetMs != 0L) {
                TimingBadgePill(
                    text = "${if (item.userOffsetMs > 0) "+" else ""}${item.userOffsetMs}ms",
                    fg = SaltTheme.colors.highlight,
                    bg = palette.accentSoft,
                    fontFamily = palette.fontFamily
                )
            }
            val statusFg = when (item.status) {
                BatchItemStatus.SAVED -> SaltTheme.colors.success
                BatchItemStatus.DEFERRED_SAVE -> SaltTheme.colors.warning
                BatchItemStatus.FAILED -> SaltTheme.colors.error
                BatchItemStatus.RUNNING -> SaltTheme.colors.highlight
                else -> palette.textSecondary
            }
            TimingBadgePill(
                text = when {
                    item.status == BatchItemStatus.RUNNING && item.stageText == "等待模型下载" -> "等待模型下载"
                    item.status == BatchItemStatus.RUNNING -> "${item.stageText} ${item.progressPct}%"
                    else -> item.status.label
                },
                fg = statusFg,
                bg = statusFg.copy(alpha = 0.12f),
                fontFamily = palette.fontFamily
            )

            if (hasDraft) {
                TimingGhostButton(
                    text = if (isPreviewing) "停止试听" else "试听",
                    palette = palette,
                    selected = isPreviewing,
                    onClick = onTogglePreview
                )
                TimingGhostButton(
                    text = "-50ms",
                    palette = palette,
                    onClick = { onOffsetNudge(-50L) }
                )
                TimingGhostButton(
                    text = "+50ms",
                    palette = palette,
                    onClick = { onOffsetNudge(50L) }
                )
                if (item.status != BatchItemStatus.SAVED) {
                    TimingSoftAccentButton(
                        text = "保存",
                        palette = palette,
                        primary = true,
                        onClick = onSave
                    )
                } else {
                    TimingGhostButton(
                        text = "重存",
                        palette = palette,
                        onClick = onSave
                    )
                }
            }
            if (!isBatchRunning &&
                item.status != BatchItemStatus.RUNNING &&
                item.status != BatchItemStatus.QUEUED
            ) {
                TimingGhostButton(
                    text = "重新打轴",
                    palette = palette,
                    onClick = onRetry
                )
            }
        }

        val err = item.errorMessage
        if (!err.isNullOrBlank()) {
            Text(
                text = "详情：$err",
                color = SaltTheme.colors.error,
                fontSize = 11.sp,
                fontFamily = palette.fontFamily,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        val conflict = item.conflictMessage
        if (!conflict.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SaltTheme.colors.warning.copy(alpha = 0.10f), SaltTheme.shapes.small)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "优先级提示：$conflict",
                    color = SaltTheme.colors.warning,
                    fontSize = 11.sp,
                    fontFamily = palette.fontFamily,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (!item.conflictSidecarPath.isNullOrBlank()) {
                    TimingGhostButton(
                        text = "归档旧外挂",
                        palette = palette,
                        onClick = onArchiveConflict
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveKaraokePreviewCard(
    draft: StoredDraft,
    positionMs: Long,
    isPlaying: Boolean,
    hostInjected: Boolean,
    palette: TimingPalette,
    controller: TimingUiController
) {
    val shiftedDoc = remember(draft.document, draft.userOffsetMs) {
        shiftDocumentTimestamps(draft.document, draft.userOffsetMs)
    }
    val singingLines = remember(shiftedDoc) {
        shiftedDoc.lines.filter { !it.isMetadataLine && it.cells.isNotEmpty() }
    }
    val activeLineIdx = remember(singingLines, positionMs) {
        val exact = singingLines.indexOfFirst { positionMs in it.startMs..it.endMs }
        if (exact >= 0) exact else singingLines.indexOfLast { it.startMs <= positionMs }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(activeLineIdx) {
        if (activeLineIdx >= 0) {
            runCatching { listState.animateScrollToItem((activeLineIdx - 1).coerceAtLeast(0)) }
        }
    }

    val titleText = remember(draft.artist, draft.title) {
        val a = draft.artist.trim()
        val t = draft.title.trim().ifEmpty { "(未知曲名)" }
        if (a.isNotEmpty()) "$a - $t" else t
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = CardDefaults.shape,
        color = CardDefaults.color,
        border = BorderStroke(Dp.Hairline, SaltTheme.colors.highlight.copy(alpha = 0.40f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(SaltTheme.colors.highlight)
                )
                Text(
                    text = "实时试听 · $titleText",
                    color = palette.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = palette.fontFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TimingBadgePill(
                    text = formatPreviewClock(positionMs),
                    fg = SaltTheme.colors.highlight,
                    bg = palette.accentSoft,
                    fontFamily = palette.fontFamily
                )
                if (draft.userOffsetMs != 0L) {
                    TimingBadgePill(
                        text = "${if (draft.userOffsetMs > 0) "+" else ""}${draft.userOffsetMs}ms",
                        fg = SaltTheme.colors.highlight,
                        bg = palette.accentSoft,
                        fontFamily = palette.fontFamily
                    )
                }
                TimingGhostButton(
                    text = "停止试听",
                    palette = palette,
                    selected = true,
                    onClick = { controller.togglePreviewDraft(draft.trackKey) }
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TimingGhostButton(
                    text = if (isPlaying) "暂停" else "播放",
                    palette = palette,
                    onClick = { controller.togglePreviewPlayPause() }
                )
                if (singingLines.isNotEmpty()) {
                    TimingGhostButton(
                        text = "跳到首句",
                        palette = palette,
                        onClick = {
                            controller.seekPreviewTo((singingLines.first().startMs - 500L).coerceAtLeast(0L))
                        }
                    )
                }
                TimingGhostButton(
                    text = "-100ms",
                    palette = palette,
                    onClick = { controller.nudgeDraftOffset(draft.trackKey, -100L) }
                )
                TimingGhostButton(
                    text = "-50ms",
                    palette = palette,
                    onClick = { controller.nudgeDraftOffset(draft.trackKey, -50L) }
                )
                TimingGhostButton(
                    text = "+50ms",
                    palette = palette,
                    onClick = { controller.nudgeDraftOffset(draft.trackKey, 50L) }
                )
                TimingGhostButton(
                    text = "+100ms",
                    palette = palette,
                    onClick = { controller.nudgeDraftOffset(draft.trackKey, 100L) }
                )
                if (draft.userOffsetMs != 0L) {
                    TimingGhostButton(
                        text = "重置",
                        palette = palette,
                        onClick = { controller.nudgeDraftOffset(draft.trackKey, 0L) }
                    )
                }
            }

            if (activeLineIdx < 0 && singingLines.isNotEmpty()) {
                val leadSec = (singingLines.first().startMs - positionMs).coerceAtLeast(0L) / 1000.0
                Text(
                    text = "前奏中 · 约 ${String.format(Locale.ROOT, "%.1f", leadSec)}s 后开始首句（点「跳到首句」或下方任意行可立即跳转）",
                    color = SaltTheme.colors.highlight,
                    fontSize = 11.sp,
                    fontFamily = palette.fontFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(136.dp)
                    .clip(SaltTheme.shapes.small)
                    .background(SaltTheme.colors.subBackground.copy(alpha = 0.45f))
            ) {
                if (singingLines.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "暂无可预览的唱词行",
                            color = palette.textMuted,
                            fontSize = 12.sp,
                            fontFamily = palette.fontFamily
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 4.dp)
                    ) {
                        itemsIndexed(
                            items = singingLines,
                            key = { idx, _ -> idx }
                        ) { idx, line ->
                            val isActive = idx == activeLineIdx
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { controller.seekPreviewTo(line.startMs) }
                                    .background(if (isActive) palette.accentSoft else Color.Transparent)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = formatPreviewClock(line.startMs),
                                    color = if (isActive) SaltTheme.colors.highlight else palette.textMuted,
                                    fontSize = 11.sp,
                                    fontFamily = palette.fontFamily
                                )
                                if (isActive) {
                                    val annotated = buildAnnotatedString {
                                        for (cell in line.cells) {
                                            val style = when {
                                                positionMs >= cell.endMs -> SpanStyle(
                                                    color = SaltTheme.colors.highlight,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                positionMs >= cell.startMs -> SpanStyle(
                                                    color = SaltTheme.colors.highlight,
                                                    fontWeight = FontWeight.Bold,
                                                    background = SaltTheme.colors.highlight.copy(alpha = 0.16f)
                                                )
                                                else -> SpanStyle(
                                                    color = palette.textPrimary.copy(alpha = 0.45f)
                                                )
                                            }
                                            withStyle(style) {
                                                append(cell.text)
                                            }
                                        }
                                    }
                                    Text(
                                        text = annotated,
                                        fontSize = 14.sp,
                                        fontFamily = palette.fontFamily,
                                        modifier = Modifier.weight(1f)
                                    )
                                } else {
                                    Text(
                                        text = line.plainText,
                                        color = palette.textSecondary,
                                        fontSize = 13.sp,
                                        fontFamily = palette.fontFamily,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (line.confidence > 0f && line.confidence < 85f) {
                                    Text(
                                        text = "${line.confidence.roundToInt()}分",
                                        color = SaltTheme.colors.warning,
                                        fontSize = 10.sp,
                                        fontFamily = palette.fontFamily
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Text(
                text = if (hostInjected) {
                    "已同步注入 SPW 原生播放页；点击上方任意歌词行可直接跳转试听，磁盘原文件未被修改"
                } else {
                    "内置逐字试听已激活（若 SPW 原生歌词页被其他歌词插件优先接管，可直接在此面板试听与微调偏移，磁盘未修改）"
                },
                color = palette.textMuted,
                fontSize = 11.sp,
                fontFamily = palette.fontFamily,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun formatPreviewClock(ms: Long): String {
    val safe = (ms.coerceAtLeast(0L) / 1000L)
    val mins = safe / 60L
    val secs = safe % 60L
    return String.format(Locale.ROOT, "%02d:%02d", mins, secs)
}
