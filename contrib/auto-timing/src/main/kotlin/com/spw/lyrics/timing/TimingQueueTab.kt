@file:OptIn(UnstableSaltUiApi::class)

package com.spw.lyrics.timing

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.Card
import com.moriafly.salt.ui.CardDefaults
import com.moriafly.salt.ui.Icon
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.icons.Check
import com.moriafly.salt.ui.icons.SaltIcons
import com.moriafly.salt.ui.icons.Uncheck
import com.moriafly.salt.ui.lazy.LazyColumn
import com.moriafly.salt.ui.lazy.itemsIndexed

@Composable
internal fun TimingQueueTab(
    controller: TimingUiController,
    palette: TimingPalette,
    onOpenSettings: () -> Unit
) {
    val allResults = controller.results
    val categoryFilter = controller.selectedCategoryFilter
    val originFilter = controller.selectedOriginFilter
    val query = controller.searchQuery.trim()
    val batchState = controller.batchState
    val selectedBatchKeys = controller.selectedBatchKeys

    val counts = remember(allResults) {
        LyricsCategory.entries.associateWith { cat -> allResults.count { it.effectiveCategory == cat } }
    }

    val filtered = remember(allResults, categoryFilter, originFilter, query) {
        allResults.filter { item ->
            (categoryFilter == null || item.effectiveCategory == categoryFilter) &&
                (originFilter == null || item.effectiveOrigin == originFilter) &&
                (query.isEmpty() ||
                    item.track.title.contains(query, ignoreCase = true) ||
                    item.track.artist.contains(query, ignoreCase = true) ||
                    item.track.album.contains(query, ignoreCase = true))
        }
    }

    val selectedTracks = remember(allResults, selectedBatchKeys) {
        allResults.filter { PathRules.normalizePathKey(it.track.rawPath) in selectedBatchKeys }
    }
    val focusedTrack = remember(allResults, controller.selectedTrackKey) {
        val key = controller.selectedTrackKey ?: return@remember null
        allResults.firstOrNull { PathRules.normalizePathKey(it.track.rawPath) == key }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 5 分类统计与胶囊筛选 + 右侧「重新扫描」
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TimingFilterChip(
                    text = "全部 (${allResults.size})",
                    selected = categoryFilter == null,
                    palette = palette,
                    onClick = { controller.updateCategoryFilter(null) }
                )
                LyricsCategory.entries.forEach { cat ->
                    TimingFilterChip(
                        text = "${cat.displayName} (${counts[cat] ?: 0})",
                        selected = categoryFilter == cat,
                        palette = palette,
                        onClick = { controller.updateCategoryFilter(if (categoryFilter == cat) null else cat) }
                    )
                }
            }

            TimingGhostButton(
                text = if (controller.isScanning) "扫描中..." else "重新扫描",
                palette = palette,
                enabled = !controller.isScanning,
                onClick = { controller.startScan(forceRefresh = true) }
            )
        }

        // 歌词格式筛选 + 搜索框
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TimingFilterChip(
                text = "全部格式",
                selected = originFilter == null,
                palette = palette,
                onClick = { controller.updateOriginFilter(null) }
            )
            LyricsOrigin.entries.forEach { origin ->
                TimingFilterChip(
                    text = origin.displayName,
                    selected = originFilter == origin,
                    palette = palette,
                    onClick = { controller.updateOriginFilter(if (originFilter == origin) null else origin) }
                )
            }
            TimingSearchField(
                value = controller.searchQuery,
                placeholder = "按歌名 / 歌手 / 专辑筛选...",
                palette = palette,
                onValueChange = { controller.updateSearchQuery(it) },
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${filtered.size} 首",
                color = palette.textMuted,
                fontSize = 12.sp,
                fontFamily = palette.fontFamily,
                softWrap = false,
                maxLines = 1
            )
        }

        // 断点续跑提示条（若上次未跑完）
        if (batchState.hasResumableWork && !batchState.isRunning) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = CardDefaults.shape,
                color = CardDefaults.color,
                border = BorderStroke(Dp.Hairline, SaltTheme.colors.highlight.copy(alpha = 0.4f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "检测到未完成的批量队列（剩余 ${batchState.queuedCount} 首排队待对齐）",
                        color = palette.textPrimary,
                        fontSize = 12.sp,
                        fontFamily = palette.fontFamily,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    TimingSoftAccentButton(
                        text = "继续批处理",
                        palette = palette,
                        primary = true,
                        onClick = { controller.resumeBatch() }
                    )
                    TimingGhostButton(
                        text = "清空队列",
                        palette = palette,
                        onClick = { controller.clearBatch() }
                    )
                }
            }
        }

        // 曲目列表：单行「歌手 - 歌曲名称」 + SaltUI 原生复选图标 + 右侧统一「逐字」胶囊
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
                        text = if (controller.isScanning) "正在扫描曲库歌词..." else "没有符合筛选条件的曲目",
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
                        key = { _, item -> PathRules.normalizePathKey(item.track.rawPath) }
                    ) { index, item ->
                        val key = PathRules.normalizePathKey(item.track.rawPath)
                        val isChecked = key in selectedBatchKeys
                        QueueTrackRow(
                            item = item,
                            checked = isChecked,
                            palette = palette,
                            onClick = { controller.toggleBatchTrackSelection(item) }
                        )
                        if (index < filtered.lastIndex) {
                            ItemDivider(
                                modifier = Modifier.padding(horizontal = 16.dp)
                            )
                        }
                    }
                }
            }
        }

        // 底部批量控制条
        BatchQueueActionBar(
            visibleTracks = filtered,
            selectedTracks = selectedTracks,
            focusedTrack = focusedTrack,
            batchState = batchState,
            exportFormatOption = controller.exportFormatOption,
            workerHealth = controller.workerHealth,
            isStartingWorker = controller.isStartingWorker,
            workerStartHint = controller.workerStartHint,
            companionDetected = controller.companionStatus.detected,
            palette = palette,
            onSelectAllLineSynced = { controller.selectAllVisibleLineSynced(filtered) },
            onClearSelection = { controller.clearBatchSelection() },
            onStartBatch = { targets -> controller.startBatchAlignment(targets) },
            onPauseBatch = { controller.pauseBatch() },
            onResumeBatch = { controller.resumeBatch() },
            onCancelBatch = { controller.cancelBatch() },
            onOpenSpwLyricsSearch = { controller.openSpwLyricsSearch() },
            onOpenSettings = onOpenSettings
        )
    }
}

@Composable
private fun QueueTrackRow(
    item: TrackLyricsScanResult,
    checked: Boolean,
    palette: TimingPalette,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val isDark = SaltTheme.configs.isDarkTheme
    val highlightBg = SaltTheme.colors.highlight.copy(alpha = if (isDark) 0.18f else 0.12f)
    val hoverBg = SaltTheme.colors.subText.copy(alpha = 0.06f)
    val bg by animateColorAsState(
        when {
            checked -> highlightBg
            hovered -> hoverBg
            else -> Color.Transparent
        },
        timingTween(110)
    )
    val isWordSynced = item.effectiveCategory == LyricsCategory.WORD_SYNCED
    val canSelect = item.isLocalWritable &&
        (item.effectiveCategory == LyricsCategory.LINE_SYNCED || item.effectiveCategory == LyricsCategory.WORD_SYNCED)
    val displayTitle = remember(item.track.artist, item.track.title) {
        val artist = item.track.artist.trim()
        val title = item.track.title.trim().ifEmpty { "(未知曲名)" }
        if (artist.isNotEmpty()) "$artist - $title" else title
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .hoverable(interactionSource = interactionSource)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
    ) {
        if (checked) {
            Spacer(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 6.dp)
                    .size(width = 3.dp, height = 18.dp)
                    .clip(CircleShape)
                    .background(SaltTheme.colors.highlight)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (checked) SaltIcons.Check else SaltIcons.Uncheck,
                contentDescription = null,
                tint = when {
                    checked -> SaltTheme.colors.highlight
                    canSelect -> SaltTheme.colors.subText.copy(alpha = 0.45f)
                    else -> SaltTheme.colors.subText.copy(alpha = 0.16f)
                },
                modifier = Modifier.size(18.dp)
            )

            Text(
                text = displayTitle,
                color = SaltTheme.colors.text,
                fontSize = 14.sp,
                fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                fontFamily = palette.fontFamily,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            if (item.effectiveOrigin != null) {
                TimingBadgePill(
                    text = item.effectiveOrigin.displayName,
                    fg = palette.textSecondary,
                    bg = palette.subtleBg,
                    fontFamily = palette.fontFamily
                )
            }
            TimingBadgePill(
                text = "逐字",
                fg = if (isWordSynced) SaltTheme.colors.success else palette.textMuted,
                bg = if (isWordSynced) SaltTheme.colors.success.copy(alpha = 0.15f) else palette.subtleBg,
                fontFamily = palette.fontFamily
            )
        }
    }
}

@Composable
private fun BatchQueueActionBar(
    visibleTracks: List<TrackLyricsScanResult>,
    selectedTracks: List<TrackLyricsScanResult>,
    focusedTrack: TrackLyricsScanResult?,
    batchState: BatchCoordinatorSnapshot,
    exportFormatOption: ExportFormatOption,
    workerHealth: WorkerHealth,
    isStartingWorker: Boolean,
    workerStartHint: String,
    companionDetected: Boolean,
    palette: TimingPalette,
    onSelectAllLineSynced: () -> Unit,
    onClearSelection: () -> Unit,
    onStartBatch: (List<TrackLyricsScanResult>) -> Unit,
    onPauseBatch: () -> Unit,
    onResumeBatch: () -> Unit,
    onCancelBatch: () -> Unit,
    onOpenSpwLyricsSearch: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val visibleLineCount = remember(visibleTracks) {
        visibleTracks.count { it.isLocalWritable && it.effectiveCategory == LyricsCategory.LINE_SYNCED }
    }
    val activeItem = remember(batchState) {
        batchState.activeTrackKey?.let { key -> batchState.items.firstOrNull { it.trackKey == key } }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = CardDefaults.shape,
        color = CardDefaults.color,
        border = CardDefaults.border
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val topLine = when {
                    batchState.isRunning && activeItem != null ->
                        "正在批量打轴：${activeItem.artist.ifBlank { "" }.let { if (it.isNotEmpty()) "$it - " else "" }}${activeItem.title}"
                    batchState.isRunning ->
                        "正在准备批量打轴队列..."
                    selectedTracks.size == 1 -> {
                        val t = selectedTracks.first().track
                        val prefix = t.artist.trim().let { if (it.isNotEmpty()) "$it - " else "" }
                        "已选 1 首：$prefix${t.title.ifBlank { "(未知曲名)" }}"
                    }
                    selectedTracks.isNotEmpty() ->
                        "已勾选 ${selectedTracks.size} 首曲目等待批量打轴"
                    else ->
                        "当前视图共 $visibleLineCount 首逐行待对齐 · 点选任意曲目勾选（支持单曲或批量）"
                }
                Text(
                    text = topLine,
                    color = palette.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = palette.fontFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                val doneCount = batchState.draftReadyCount + batchState.savedCount + batchState.deferredCount
                val totalCount = batchState.items.size
                val statusLine = when {
                    batchState.isRunning && isStartingWorker ->
                        workerStartHint.ifBlank { "正在自动唤醒本地对齐引擎..." }
                    batchState.isRunning && batchState.activeStageText == "等待模型下载" ->
                        "进度 $doneCount/$totalCount · 等待模型下载完成后自动开始对齐"
                    batchState.isRunning ->
                        "进度 $doneCount/$totalCount · ${batchState.activeStageText.ifBlank { "处理中" }} (${batchState.activeProgressPct}%)"
                    isStartingWorker ->
                        workerStartHint.ifBlank { "正在准备本地对齐引擎..." }
                    workerHealth.online ->
                        "引擎已就绪（${workerHealth.device}）· 格式：${exportFormatOption.displayName} · ${if (batchState.autoSaveHighConfidence) "高置信自动保存" else "先暂存草稿"}"
                    else ->
                        "点击按钮将自动唤醒本地引擎 · 默认导出：${exportFormatOption.displayName}"
                }
                Text(
                    text = statusLine,
                    color = palette.textSecondary,
                    fontSize = 11.sp,
                    fontFamily = palette.fontFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (focusedTrack?.effectiveCategory == LyricsCategory.NO_LYRICS && companionDetected && !batchState.isRunning) {
                    TimingGhostButton(
                        text = "去 SPW-Lyrics 搜词",
                        palette = palette,
                        onClick = onOpenSpwLyricsSearch
                    )
                }
                if (!batchState.isRunning) {
                    if (selectedTracks.isNotEmpty()) {
                        TimingGhostButton(
                            text = "清空勾选",
                            palette = palette,
                            onClick = onClearSelection
                        )
                    } else if (visibleLineCount > 0) {
                        TimingGhostButton(
                            text = "全选逐行 ($visibleLineCount)",
                            palette = palette,
                            onClick = onSelectAllLineSynced
                        )
                    }
                    TimingGhostButton(
                        text = "格式设置",
                        palette = palette,
                        onClick = onOpenSettings
                    )
                    if (batchState.isPaused && batchState.hasResumableWork && selectedTracks.isEmpty()) {
                        TimingSoftAccentButton(
                            text = "继续 (${batchState.queuedCount})",
                            palette = palette,
                            primary = true,
                            onClick = onResumeBatch
                        )
                    } else {
                        val canStart = selectedTracks.isNotEmpty()
                        TimingSoftAccentButton(
                            text = if (canStart) "AI 批量打轴 (${selectedTracks.size})" else "AI 批量打轴",
                            palette = palette,
                            enabled = canStart,
                            primary = canStart,
                            onClick = { onStartBatch(selectedTracks) }
                        )
                    }
                } else {
                    TimingGhostButton(
                        text = "暂停",
                        palette = palette,
                        onClick = onPauseBatch
                    )
                    TimingGhostButton(
                        text = "取消",
                        palette = palette,
                        onClick = onCancelBatch
                    )
                }
            }
        }
    }
}
