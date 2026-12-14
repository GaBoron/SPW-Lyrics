@file:OptIn(UnstableSaltUiApi::class)

package com.spw.lyrics.timing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.Button
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.Card
import com.moriafly.salt.ui.CardDefaults
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.Icon
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.ItemOuterTitle
import com.moriafly.salt.ui.ItemTip
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.dialog.AdaptiveDialogSize
import com.moriafly.salt.ui.dialog.BasicAdaptiveDialog
import com.moriafly.salt.ui.dialog.DialogDefaults
import com.moriafly.salt.ui.dialog.DialogTitle
import com.moriafly.salt.ui.icons.Check
import com.moriafly.salt.ui.icons.SaltIcons
import com.moriafly.salt.ui.icons.Uncheck
import kotlin.math.roundToInt

/**
 * 原生 SaltUI 模型下载管理弹窗：
 * 按本机显卡显存大小标出推荐体量，支持实时速率/断点续传下载与一键切换当前对齐引擎。
 */
@Composable
internal fun TimingModelManagerDialog(
    controller: TimingUiController,
    palette: TimingPalette
) {
    val catalog = controller.modelCatalog
    val health = controller.workerHealth
    val download = controller.standaloneModelDownload.takeIf { it.active || !it.error.isNullOrBlank() }
        ?: controller.batchState.modelDownload.takeIf { it.active }
        ?: health.modelDownload

    val vramMb = catalog?.vramMb ?: health.vramMb
    val gpuName = catalog?.gpuName?.ifBlank { health.gpuName } ?: health.gpuName
    val device = catalog?.device?.ifBlank { health.device } ?: health.device
    val selectedVariant = controller.alignmentSettings.modelVariant.lowercase()
    val effectiveSelectedId = if (selectedVariant == "auto") {
        catalog?.selectedAlignId ?: catalog?.recommendedAlignId ?: "fp16"
    } else {
        selectedVariant
    }

    val hardwareSummary = buildString {
        if (gpuName.isNotBlank() && vramMb > 0) {
            val vramGb = (vramMb / 1024.0 * 10.0).roundToInt() / 10.0
            append("当前显卡：$gpuName · ${vramGb} GB 显存")
            if (device.isNotBlank()) append("（$device）")
            append(" · 已按显存为您标出推荐引擎")
        } else if (device.isNotBlank()) {
            append("当前计算设备：$device · 建议优先使用轻量版 (Q4F16)")
        } else {
            append("正在检测硬件与模型缓存状态...")
        }
    }

    val isDark = SaltTheme.configs.isDarkTheme
    val rawDialogBg = DialogDefaults.containerColor
    val baseSolid = if (isDark) Color(0xFF2B2B2B) else Color.White
    val dialogBg = if (rawDialogBg.alpha >= 0.98f) rawDialogBg else rawDialogBg.compositeOver(baseSolid)
    val sectionBg = if (isDark) Color(0xFF353535) else Color(0xFFF3F4F6)

    BasicAdaptiveDialog(
        onDismissRequest = { controller.closeModelManagerDialog() },
        size = AdaptiveDialogSize.Max
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = DialogDefaults.shape,
            color = dialogBg,
            border = DialogDefaults.border
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DialogTitle(text = "模型下载管理")

                Text(
                    text = hardwareSummary,
                    style = SaltTheme.textStyles.sub,
                    color = SaltTheme.colors.subText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                if (download.active) {
                    DialogDownloadBanner(
                        download = download,
                        onCancel = { controller.cancelModelDownloadAsync() }
                    )
                } else if (!download.error.isNullOrBlank()) {
                    Text(
                        text = "最近一次下载中断：${download.error}",
                        style = SaltTheme.textStyles.sub,
                        color = SaltTheme.colors.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (catalog == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (controller.isLoadingModelCatalog) "正在读取本地模型目录与显卡信息..." else "未能读取模型列表，请点下方刷新重试",
                            style = SaltTheme.textStyles.sub,
                            color = SaltTheme.colors.subText
                        )
                    }
                } else {
                    val singingItems = catalog.items.filter { it.kind == "singing" }
                    val alignItems = catalog.items.filter { it.kind == "align" }
                    val vocalItems = catalog.items.filter { it.kind == "vocal" }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (singingItems.isNotEmpty()) {
                            ModelCatalogGroup(
                                title = "歌声专用对齐模型（中/日/英首选）",
                                items = singingItems,
                                effectiveSelectedId = effectiveSelectedId,
                                download = download,
                                sectionBg = sectionBg,
                                palette = palette,
                                controller = controller
                            )
                        }

                        ModelCatalogGroup(
                            title = "多语种通用对齐模型（MMS-FA，按显存选择体量）",
                            items = alignItems,
                            effectiveSelectedId = effectiveSelectedId,
                            download = download,
                            sectionBg = sectionBg,
                            palette = palette,
                            controller = controller
                        )

                        ItemOuterTitle(text = "人声分离辅助模型")
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = CardDefaults.shape,
                            color = sectionBg,
                            border = CardDefaults.border
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                if (vocalItems.isEmpty()) {
                                    ItemTip(text = "暂无人声模型条目")
                                } else {
                                    vocalItems.forEach { item ->
                                        val isDownloadingThis = download.active && download.modelId == item.id
                                        ModelCatalogRow(
                                            item = item,
                                            isSelected = item.downloaded,
                                            showSelector = false,
                                            isDownloadingThis = isDownloadingThis,
                                            downloadPercent = download.percent,
                                            otherDownloadActive = download.active && !isDownloadingThis,
                                            palette = palette,
                                            onSelect = { },
                                            onDownload = { controller.downloadModelAsync(item.id, autoSelectAlign = false) },
                                            onActivate = { }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { controller.openModelsDirectory() },
                        text = "打开模型目录",
                        appearance = ButtonAppearance.Subtle,
                        size = ControlSize.Small
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Button(
                        onClick = { controller.setModelVariant("auto") },
                        text = "恢复自动推荐",
                        enabled = selectedVariant != "auto",
                        appearance = ButtonAppearance.Subtle,
                        size = ControlSize.Small
                    )
                    Button(
                        onClick = { controller.refreshModelCatalogAsync(ensureStarted = true) },
                        text = if (controller.isLoadingModelCatalog) "刷新中..." else "刷新状态",
                        enabled = !controller.isLoadingModelCatalog,
                        appearance = ButtonAppearance.Subtle,
                        size = ControlSize.Small
                    )
                    Button(
                        onClick = { controller.closeModelManagerDialog() },
                        text = "完成",
                        appearance = ButtonAppearance.Filled,
                        size = ControlSize.Small
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelCatalogGroup(
    title: String,
    items: List<ModelCatalogItem>,
    effectiveSelectedId: String,
    download: ModelDownloadStatus,
    sectionBg: Color,
    palette: TimingPalette,
    controller: TimingUiController
) {
    ItemOuterTitle(text = title)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = CardDefaults.shape,
        color = sectionBg,
        border = CardDefaults.border
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            items.forEachIndexed { idx, item ->
                val isSelected = effectiveSelectedId == item.id
                val isDownloadingThis = download.active && download.modelId == item.id
                ModelCatalogRow(
                    item = item,
                    isSelected = isSelected,
                    showSelector = true,
                    isDownloadingThis = isDownloadingThis,
                    downloadPercent = download.percent,
                    otherDownloadActive = download.active && !isDownloadingThis,
                    palette = palette,
                    onSelect = {
                        if (item.downloaded) controller.setModelVariant(item.id)
                    },
                    onDownload = { controller.downloadModelAsync(item.id, autoSelectAlign = true) },
                    onActivate = { controller.setModelVariant(item.id) }
                )
                if (idx < items.lastIndex) {
                    ItemDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@Composable
private fun DialogDownloadBanner(
    download: ModelDownloadStatus,
    onCancel: () -> Unit
) {
    val speed = if (download.speedMbPerSec > 0.01) " · ${download.speedMbPerSec} MB/s" else ""
    val detail = if (download.totalMb > 0.0) {
        "${download.percent}% · ${download.downloadedMb}/${download.totalMb} MB$speed"
    } else {
        "正在连接下载节点..."
    }
    val fraction = (download.percent / 100f).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SaltTheme.shapes.medium)
            .background(SaltTheme.colors.highlight.copy(alpha = 0.08f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "正在下载：${download.label.ifBlank { download.modelId }}",
                    style = SaltTheme.textStyles.main,
                    color = SaltTheme.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = detail,
                    style = SaltTheme.textStyles.sub,
                    color = SaltTheme.colors.highlight,
                    maxLines = 1
                )
            }
            Button(
                onClick = onCancel,
                text = "取消下载",
                appearance = ButtonAppearance.Subtle,
                size = ControlSize.Small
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

@Composable
private fun ModelCatalogRow(
    item: ModelCatalogItem,
    isSelected: Boolean,
    showSelector: Boolean,
    isDownloadingThis: Boolean,
    downloadPercent: Int,
    otherDownloadActive: Boolean,
    palette: TimingPalette,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onActivate: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = showSelector && item.downloaded, onClick = onSelect)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (showSelector) {
            Icon(
                imageVector = if (isSelected) SaltIcons.Check else SaltIcons.Uncheck,
                contentDescription = null,
                tint = if (isSelected) SaltTheme.colors.highlight else SaltTheme.colors.subText.copy(alpha = if (item.downloaded) 0.45f else 0.18f),
                modifier = Modifier.size(18.dp)
            )
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = item.name,
                    color = SaltTheme.colors.text,
                    fontSize = 13.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    fontFamily = palette.fontFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${item.sizeMb} MB",
                    style = SaltTheme.textStyles.sub,
                    color = SaltTheme.colors.subText
                )
                if (item.recommended) {
                    TimingBadgePill(
                        text = "推荐",
                        fg = SaltTheme.colors.highlight,
                        bg = SaltTheme.colors.highlight.copy(alpha = 0.14f),
                        fontFamily = palette.fontFamily
                    )
                }
                if (item.downloaded) {
                    TimingBadgePill(
                        text = "已下载",
                        fg = SaltTheme.colors.success,
                        bg = SaltTheme.colors.success.copy(alpha = 0.14f),
                        fontFamily = palette.fontFamily
                    )
                }
            }
            Text(
                text = "${item.description} · ${item.vramHint}",
                style = SaltTheme.textStyles.sub,
                color = SaltTheme.colors.subText,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        when {
            isDownloadingThis -> {
                TimingBadgePill(
                    text = "下载中 $downloadPercent%",
                    fg = SaltTheme.colors.highlight,
                    bg = SaltTheme.colors.highlight.copy(alpha = 0.14f),
                    fontFamily = palette.fontFamily
                )
            }
            !item.downloaded -> {
                Button(
                    onClick = onDownload,
                    text = "下载",
                    enabled = !otherDownloadActive,
                    appearance = if (item.recommended) ButtonAppearance.Filled else ButtonAppearance.Subtle,
                    size = ControlSize.Small
                )
            }
            showSelector && isSelected -> {
                Button(
                    onClick = {},
                    text = "使用中",
                    enabled = false,
                    appearance = ButtonAppearance.Subtle,
                    size = ControlSize.Small
                )
            }
            showSelector -> {
                Button(
                    onClick = onActivate,
                    text = "切换使用",
                    appearance = ButtonAppearance.Subtle,
                    size = ControlSize.Small
                )
            }
        }
    }
}
