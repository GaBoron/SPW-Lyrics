package dev.gaboron.spwlyrics.integration.batchui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.application.LyricsBatchItem
import dev.gaboron.spwlyrics.application.LyricsBatchItemState
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.ExportLogsLink
import dev.gaboron.spwlyrics.integration.workspace.LyricsListDivider
import dev.gaboron.spwlyrics.integration.workspace.LyricsPageTransition
import dev.gaboron.spwlyrics.integration.workspace.LyricsSection

/** Dedicated results view grouping batch items into pending, succeeded, and failed buckets. */
@Composable
internal fun BatchResultsPage(
    state: BatchProcessingState,
    counts: BatchFilterCounts,
    selectedTab: BatchTrackFilterTab,
    onSelectTab: (BatchTrackFilterTab) -> Unit,
    keyword: String,
    onKeywordChange: (String) -> Unit,
    editable: Boolean,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
    onEdit: (TrackQuery) -> Unit,
    onBack: () -> Unit,
    shownEditing: Boolean,
    paneWidth: Dp,
    editorContent: @Composable (Modifier) -> Unit,
) {
    val activeTab = if (selectedTab == BatchTrackFilterTab.ALL) defaultBatchResultsTab(counts) else selectedTab
    val visibleItems = remember(state.snapshot.items, state.keys, activeTab, keyword) {
        filterBatchItems(state.snapshot.items, state.keys, activeTab, keyword)
    }
    val list = rememberLazyListState()
    LaunchedEffect(activeTab, keyword) {
        if (list.firstVisibleItemIndex > 0) list.scrollToItem(0)
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Header navigation and batch result actions.
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DesktopButton("返回批量管理", onBack, glyph = DesktopGlyph.Back)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (state.snapshot.writingMetadata) "批量写入结果 · ${state.stateText}"
                    else "批量处理结果 · ${state.stateText}",
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (state.snapshot.writingMetadata) "按「等待处理 / 处理成功 / 处理失败」分类查看写入状态与失败原因。"
                    else "按「等待处理 / 处理成功 / 处理失败」分类查看缓存状态与失败原因。",
                    color = SaltTheme.colors.subText,
                    style = SaltTheme.textStyles.sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (counts.failed > 0) ExportLogsLink()
            if (!state.active && counts.failed > 0) {
                DesktopButton(
                    "重试失败项 (${counts.failed})",
                    onRetry,
                    enabled = retryEnabled,
                    primary = activeTab == BatchTrackFilterTab.FAILED,
                )
            }
        }

        // Three summary cards acting as direct category tabs.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BatchResultCategoryCard(
                title = BatchTrackFilterTab.PENDING.label,
                count = counts.pending,
                subtitle = if (counts.searching > 0) "含 ${counts.searching} 首正在处理" else "待开始或已停止",
                selected = activeTab == BatchTrackFilterTab.PENDING,
                accent = SaltTheme.colors.highlight,
                onClick = { onSelectTab(BatchTrackFilterTab.PENDING) },
                modifier = Modifier.weight(1f),
            )
            BatchResultCategoryCard(
                title = BatchTrackFilterTab.SUCCEEDED.label,
                count = counts.succeeded,
                subtitle = if (state.snapshot.writingMetadata) {
                    if (counts.cached > 0) "已写入检查 ${counts.completed} · 已有缓存 ${counts.cached}" else "已完成写入检查"
                } else {
                    "新缓存 ${counts.completed} · 已有缓存 ${counts.cached}"
                },
                selected = activeTab == BatchTrackFilterTab.SUCCEEDED,
                accent = SaltTheme.colors.highlight,
                onClick = { onSelectTab(BatchTrackFilterTab.SUCCEEDED) },
                modifier = Modifier.weight(1f),
            )
            BatchResultCategoryCard(
                title = BatchTrackFilterTab.FAILED.label,
                count = counts.failed,
                subtitle = if (counts.failed > 0) "集中查看报错原因并排查" else "当前无报错项",
                selected = activeTab == BatchTrackFilterTab.FAILED,
                accent = if (counts.failed > 0) SaltTheme.colors.error else SaltTheme.colors.highlight,
                emphasizeCount = counts.failed > 0,
                onClick = { onSelectTab(BatchTrackFilterTab.FAILED) },
                modifier = Modifier.weight(1f),
            )
        }

        // Quick search within the current category.
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DesktopField(
                value = keyword,
                onValueChange = onKeywordChange,
                modifier = Modifier.weight(1f),
                placeholder = "在「${activeTab.label}」中搜索歌名或歌手",
                glyph = DesktopGlyph.Search,
                suffix = if (keyword.isNotBlank()) "${visibleItems.size} / ${counts.countFor(activeTab)}" else null,
            )
            if (keyword.isNotBlank()) {
                DesktopIconButton("清除搜索", DesktopGlyph.Exit, { onKeywordChange("") })
            }
        }

        // Main results list with optional slide-in metadata editor.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth >= 900.dp
            val resultList: @Composable (Modifier) -> Unit = { modifier ->
                LyricsSection(modifier) {
                    Crossfade(visibleItems.isEmpty(), animationSpec = tween(180), label = "batch results empty") { empty ->
                        if (empty) {
                            val (title, detail) = when {
                                keyword.isNotBlank() -> "没有匹配的歌曲" to "试试其他歌名或歌手，或清除搜索词"
                                activeTab == BatchTrackFilterTab.PENDING -> "没有等待处理的歌曲" to "所有已选歌曲均已处理完成"
                                activeTab == BatchTrackFilterTab.SUCCEEDED -> "暂无处理成功的歌曲" to "任务完成或已有有效缓存后会显示在这里"
                                else -> "没有失败项" to "当前没有需要排查的报错歌曲"
                            }
                            EmptyWorkspace(title, detail, glyph = if (keyword.isNotBlank()) DesktopGlyph.Search else DesktopGlyph.Library)
                        } else {
                            Box(Modifier.fillMaxSize()) {
                                LazyColumn(
                                    Modifier.fillMaxSize().padding(end = 12.dp),
                                    state = list,
                                    contentPadding = PaddingValues(4.dp),
                                ) {
                                    items(visibleItems, key = { "${it.index}:${it.key}" }) { entry ->
                                        Column(Modifier.animateItem()) {
                                            BatchResultRow(
                                                item = entry.item,
                                                writingMetadata = state.snapshot.writingMetadata,
                                                editable = editable,
                                                onEdit = { onEdit(entry.item.query) },
                                            )
                                            LyricsListDivider()
                                        }
                                    }
                                }
                                VerticalScrollbar(
                                    rememberScrollbarAdapter(list),
                                    Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                                )
                            }
                        }
                    }
                }
            }
            if (wide) Row(Modifier.fillMaxSize()) {
                resultList(Modifier.weight(1f).fillMaxHeight())
                BatchEditorPane(paneWidth) { editorContent(Modifier.fillMaxSize()) }
            } else LyricsPageTransition(shownEditing, { if (it) 1 else 0 }, Modifier.fillMaxSize()) { detail ->
                if (detail) editorContent(Modifier.fillMaxSize()) else resultList(Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun BatchResultCategoryCard(
    title: String,
    count: Int,
    subtitle: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasizeCount: Boolean = false,
) {
    val shape = SaltTheme.shapes.medium
    val bg by animateColorAsState(
        if (selected) accent.copy(alpha = 0.12f) else SaltTheme.colors.subBackground,
        tween(180),
        label = "result card bg",
    )
    val border by animateColorAsState(
        if (selected) accent.copy(alpha = 0.65f) else SaltTheme.colors.stroke,
        tween(180),
        label = "result card border",
    )
    val countColor by animateColorAsState(
        when {
            emphasizeCount -> SaltTheme.colors.error
            selected -> accent
            else -> SaltTheme.colors.text
        },
        tween(180),
        label = "result card count",
    )
    Column(
        modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                title,
                style = SaltTheme.textStyles.sub,
                color = if (selected) countColor else SaltTheme.colors.subText,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
            )
            Text(
                "$count 首",
                color = countColor,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
        Text(
            subtitle,
            style = SaltTheme.textStyles.sub,
            color = SaltTheme.colors.subText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BatchResultRow(
    item: LyricsBatchItem,
    writingMetadata: Boolean,
    editable: Boolean,
    onEdit: () -> Unit,
) {
    val isFailed = item.state == LyricsBatchItemState.FAILED
    val badgeLabel = when (item.state) {
        LyricsBatchItemState.WAITING -> "等待处理"
        LyricsBatchItemState.SEARCHING -> "处理中 ${(item.progress * 100).toInt()}%"
        LyricsBatchItemState.COMPLETED -> if (item.metadataResult != null || writingMetadata) "已完成写入检查" else "已缓存"
        LyricsBatchItemState.CACHED -> "已有缓存"
        LyricsBatchItemState.FAILED -> "处理失败"
        LyricsBatchItemState.CANCELLED -> "已停止"
        LyricsBatchItemState.EXCLUDED -> "未选择"
    }
    val badgeTint = when (item.state) {
        LyricsBatchItemState.FAILED -> SaltTheme.colors.error
        LyricsBatchItemState.SEARCHING, LyricsBatchItemState.COMPLETED -> SaltTheme.colors.highlight
        else -> SaltTheme.colors.subText
    }
    val badgeFill = when (item.state) {
        LyricsBatchItemState.FAILED -> SaltTheme.colors.error.copy(alpha = 0.12f)
        LyricsBatchItemState.SEARCHING, LyricsBatchItemState.COMPLETED -> SaltTheme.colors.highlight.copy(alpha = 0.12f)
        LyricsBatchItemState.CACHED -> SaltTheme.colors.stroke.copy(alpha = 0.35f)
        else -> Color.Transparent
    }
    val badgeBorder = when (item.state) {
        LyricsBatchItemState.FAILED -> SaltTheme.colors.error.copy(alpha = 0.35f)
        LyricsBatchItemState.SEARCHING, LyricsBatchItemState.COMPLETED -> SaltTheme.colors.highlight.copy(alpha = 0.35f)
        else -> SaltTheme.colors.stroke.copy(alpha = 0.7f)
    }
    val detail = if (isFailed) {
        item.message.ifBlank { "未知错误" }
    } else {
        listOfNotNull(
            item.metadataResult?.takeIf(String::isNotBlank),
            listOf(item.source, item.quality).filter(String::isNotBlank).joinToString(" · ").takeIf(String::isNotBlank),
        ).joinToString(" · ").ifBlank { item.stage.ifBlank { item.message } }
    }

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    item.query.title,
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(badgeFill)
                        .border(1.dp, badgeBorder, RoundedCornerShape(6.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(badgeLabel, style = SaltTheme.textStyles.sub, color = badgeTint, maxLines = 1)
                }
            }
            Text(
                item.query.artists.joinToString(" / ").ifBlank { item.query.album },
                color = SaltTheme.colors.subText,
                style = SaltTheme.textStyles.sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail.isNotBlank()) {
                DesktopTooltip(detail) {
                    Text(
                        detail,
                        color = if (isFailed) SaltTheme.colors.error else SaltTheme.colors.subText,
                        style = SaltTheme.textStyles.sub,
                        maxLines = if (isFailed) 3 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        DesktopIconButton("编辑 ${item.query.title} 的元数据", DesktopGlyph.Edit, onEdit, enabled = editable)
    }
}
