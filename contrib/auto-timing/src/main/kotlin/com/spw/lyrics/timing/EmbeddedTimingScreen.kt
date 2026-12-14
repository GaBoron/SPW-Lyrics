@file:OptIn(UnstableSaltUiApi::class)

package com.spw.lyrics.timing

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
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
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.screen.TitleBarButton

@Composable
internal fun EmbeddedTimingScreen(
    controller: TimingUiController,
    startInsetDp: Float
) {
    val palette = rememberTimingPalette()
    val hostNavigator = rememberHostNavigator()
    val (hostTopInset, hostTitleBarHeight) = rememberHostScreenHeaderMetrics()
    val allResults = controller.results
    val batchState = controller.batchState
    val modelDownload = controller.standaloneModelDownload.takeIf { it.active }
        ?: batchState.modelDownload.takeIf { it.active }
        ?: controller.workerHealth.modelDownload.takeIf { it.active }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = startInsetDp.dp)
            .trapOverlayFocus()
            .background(palette.canvasBg)
    ) {
        HostInputShield()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = hostTopInset,
                    bottom = 96.dp,
                    start = SaltTheme.dimens.padding,
                    end = SaltTheme.dimens.padding
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 56dp SaltUI 原生页面头：LargeTitle + 3 标签页 + Aura 同款齿轮设置入口
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(hostTitleBarHeight),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "逐字打轴",
                        style = SaltTheme.textStyles.largeTitle,
                        color = SaltTheme.colors.text,
                        maxLines = 1
                    )
                    val summaryText = when {
                        controller.isScanning && controller.scanTotal > 0 ->
                            "扫描中 ${controller.scanProgress}/${controller.scanTotal}"
                        controller.isScanning ->
                            "正在扫描..."
                        allResults.isNotEmpty() ->
                            "${allResults.size} 首"
                        else ->
                            ""
                    }
                    if (summaryText.isNotEmpty()) {
                        Text(
                            text = summaryText,
                            style = SaltTheme.textStyles.sub,
                            color = SaltTheme.colors.subText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 14.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    WorkbenchTab.entries.forEach { tab ->
                        val label = when (tab) {
                            WorkbenchTab.REVIEW -> {
                                val n = batchState.items.size
                                if (n > 0) "${tab.label} ($n)" else tab.label
                            }
                            else -> tab.label
                        }
                        TimingFilterChip(
                            text = label,
                            selected = controller.activeTab == tab,
                            palette = palette,
                            onClick = { controller.selectTab(tab) }
                        )
                    }

                    TitleBarButton(
                        onClick = { openHostPluginConfigPage(hostNavigator) }
                    ) {
                        SettingsGearIcon(color = SaltTheme.colors.text, size = 16.dp)
                    }
                }
            }

            // 独立模型下载进度卡片（与单曲对齐进度分离）
            if (modelDownload != null) {
                ModelDownloadProgressCard(
                    download = modelDownload,
                    onCancel = { controller.cancelModelDownloadAsync() }
                )
            }

            controller.statusBanner?.let { msg ->
                val isError = msg.contains("失败") || msg.contains("警告") || msg.contains("未授予")
                val accent = if (isError) SaltTheme.colors.error else SaltTheme.colors.highlight
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = CardDefaults.shape,
                    color = CardDefaults.color,
                    border = BorderStroke(Dp.Hairline, accent.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(accent)
                        )
                        Text(
                            text = msg,
                            color = palette.textPrimary,
                            fontSize = 12.sp,
                            fontFamily = palette.fontFamily,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "关闭",
                            color = palette.textMuted,
                            fontSize = 11.sp,
                            fontFamily = palette.fontFamily,
                            modifier = Modifier
                                .clip(SaltTheme.shapes.small)
                                .clickable { controller.dismissStatusBanner() }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (controller.activeTab) {
                    WorkbenchTab.QUEUE -> TimingQueueTab(
                        controller = controller,
                        palette = palette,
                        onOpenSettings = { openHostPluginConfigPage(hostNavigator) }
                    )
                    WorkbenchTab.REVIEW -> TimingReviewTab(
                        controller = controller,
                        palette = palette
                    )
                    WorkbenchTab.ENGINE -> TimingEngineTab(
                        controller = controller,
                        palette = palette,
                        onOpenSettings = { openHostPluginConfigPage(hostNavigator) }
                    )
                }
            }
        }

        if (controller.showModelManagerDialog) {
            TimingModelManagerDialog(controller = controller, palette = palette)
        }
    }
}

@Composable
private fun ModelDownloadProgressCard(
    download: ModelDownloadStatus,
    onCancel: () -> Unit
) {
    val label = download.label.ifBlank { "AI 模型权重" }
    val speed = if (download.speedMbPerSec > 0.01) " · ${download.speedMbPerSec} MB/s" else ""
    val sizeDetail = if (download.totalMb > 0.0) {
        "${download.percent}% · ${download.downloadedMb} / ${download.totalMb} MB$speed"
    } else {
        "正在连接下载节点..."
    }
    val fraction = (download.percent / 100f).coerceIn(0f, 1f)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = CardDefaults.shape,
        color = CardDefaults.color,
        border = BorderStroke(Dp.Hairline, SaltTheme.colors.highlight.copy(alpha = 0.35f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "模型下载：$label",
                    style = SaltTheme.textStyles.main,
                    color = SaltTheme.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = sizeDetail,
                    style = SaltTheme.textStyles.sub,
                    color = SaltTheme.colors.highlight,
                    maxLines = 1
                )
                Text(
                    text = "取消",
                    style = SaltTheme.textStyles.sub,
                    color = SaltTheme.colors.subText,
                    modifier = Modifier
                        .clip(SaltTheme.shapes.small)
                        .clickable { onCancel() }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(SaltTheme.colors.stroke)
            ) {
                if (fraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction)
                            .clip(CircleShape)
                            .background(SaltTheme.colors.highlight)
                    )
                }
            }
        }
    }
}

@Composable
internal fun TimingBadgePill(
    text: String,
    fg: Color,
    bg: Color,
    fontFamily: androidx.compose.ui.text.font.FontFamily?
) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 9.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = fontFamily,
            maxLines = 1
        )
    }
}
