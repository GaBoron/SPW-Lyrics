package dev.gaboron.spwlyrics.integration.batchui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import dev.gaboron.spwlyrics.application.LyricsBatchItemState
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget
import dev.gaboron.spwlyrics.integration.workspace.LyricsListDivider
import dev.gaboron.spwlyrics.integration.workspace.LyricsSection

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun BatchTrackList(
    state: BatchProcessingState,
    selectedCount: Int,
    counts: BatchFilterCounts,
    keyword: String,
    onKeywordChange: (String) -> Unit,
    filterTab: BatchTrackFilterTab,
    onFilterTabChange: (BatchTrackFilterTab) -> Unit,
    select: (String) -> Unit,
    selectAll: (Boolean) -> Unit,
    selectKeys: (Collection<String>, Boolean) -> Unit,
    edit: (TrackQuery) -> Unit,
    modifier: Modifier,
) {
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val scrollbar = remember { MutableInteractionSource() }
    val total = state.snapshot.items.size
    val visibleItems = remember(state.snapshot.items, state.keys, filterTab, keyword) {
        filterBatchItems(state.snapshot.items, state.keys, filterTab, keyword)
    }
    val visibleKeys = remember(visibleItems) { visibleItems.map { it.key } }
    val visibleSelectedCount = remember(visibleItems, state.selectedKeys) {
        visibleItems.count { it.key in state.selectedKeys }
    }
    val filtered = keyword.isNotBlank() || filterTab != BatchTrackFilterTab.ALL
    val following = rememberBatchAutoFollow(state, visibleItems, list, scrollbar)
    var cursor by remember { mutableStateOf(-1) }

    LaunchedEffect(filterTab, keyword) {
        cursor = -1
        if (list.firstVisibleItemIndex > 0) list.scrollToItem(0)
    }
    LaunchedEffect(cursor, visibleItems.size) {
        if (cursor in visibleItems.indices && list.layoutInfo.visibleItemsInfo.none { it.index == cursor }) {
            list.animateScrollToItem(cursor)
        }
    }

    LyricsSection(modifier) {
        Crossfade(total == 0, animationSpec = tween(200), label = "batch list content") { empty ->
            if (empty) {
                Box(Modifier.fillMaxSize()) {
                    EmptyWorkspace(
                        if (state.busy) "正在读取音乐库" else "音乐库中暂无歌曲",
                        if (state.busy) "" else "在 SPW 扫描歌曲后，点击刷新音乐库",
                        loading = state.busy,
                        glyph = DesktopGlyph.Library,
                    )
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    // Quick search and status filter bar for large libraries.
                    BatchTrackFilterBar(
                        keyword = keyword,
                        onKeywordChange = onKeywordChange,
                        filterTab = filterTab,
                        onFilterTabChange = onFilterTabChange,
                        counts = counts,
                        matchedCount = visibleItems.size,
                    )
                    ItemDivider(startIndent = 0.dp)
                    BatchTrackListHeader(
                        selectedCount = selectedCount,
                        total = total,
                        visibleSelectedCount = visibleSelectedCount,
                        visibleCount = visibleItems.size,
                        filtered = filtered,
                        editable = state.editable,
                        active = state.active,
                        onClearFilter = {
                            onKeywordChange("")
                            onFilterTabChange(BatchTrackFilterTab.ALL)
                        },
                        onToggleAll = {
                            if (filtered) {
                                selectKeys(visibleKeys, visibleSelectedCount < visibleItems.size)
                            } else {
                                selectAll(selectedCount < total)
                            }
                        },
                    )
                    ItemDivider(startIndent = 0.dp)
                    if (visibleItems.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            EmptyWorkspace(
                                if (keyword.isNotBlank()) "没有匹配的歌曲" else "「${filterTab.label}」暂无歌曲",
                                if (keyword.isNotBlank()) "试试其他歌名或歌手，或清除搜索条件" else "切换其他状态分组即可查看全部歌曲",
                                glyph = DesktopGlyph.Search,
                            )
                        }
                    } else {
                        Box(
                            Modifier.weight(1f).fillMaxWidth().then(following.modifier).focusRequester(focus).onPreviewKeyEvent { event ->
                                if (event.type != KeyEventType.KeyDown || visibleItems.isEmpty()) false else {
                                    if (event.key in listOf(
                                            Key.DirectionDown, Key.DirectionUp, Key.PageDown, Key.PageUp,
                                            Key.MoveHome, Key.MoveEnd, Key.Spacebar,
                                        )
                                    ) following.userInput()
                                    when (event.key) {
                                        Key.DirectionDown -> { cursor = (cursor + 1).coerceAtMost(visibleItems.lastIndex); true }
                                        Key.DirectionUp -> { cursor = (cursor - 1).coerceIn(0, visibleItems.lastIndex); true }
                                        Key.Spacebar -> if (state.editable) { visibleItems.getOrNull(cursor)?.key?.let(select); true } else false
                                        else -> false
                                    }
                                }
                            }.focusable()
                        ) {
                            LazyColumn(Modifier.fillMaxSize().padding(end = 12.dp), state = list, contentPadding = PaddingValues(4.dp)) {
                                itemsIndexed(visibleItems, key = { _, entry -> "${entry.index}:${entry.key}" }) { visibleIndex, entry ->
                                    val target = if (entry.index == 0) Modifier.tutorialTarget(BatchTutorialTarget.TRACKS) else Modifier
                                    Column(target.animateItem()) {
                                        BatchTrackRow(
                                            entry.item,
                                            entry.key in state.selectedKeys,
                                            cursor == visibleIndex || entry.item.state == LyricsBatchItemState.SEARCHING,
                                            state.editable,
                                            { edit(entry.item.query) },
                                        ) {
                                            focus.requestFocus()
                                            cursor = visibleIndex
                                            select(entry.key)
                                        }
                                        LyricsListDivider()
                                    }
                                }
                            }
                            VerticalScrollbar(
                                rememberScrollbarAdapter(list),
                                Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                                interactionSource = scrollbar,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchTrackFilterBar(
    keyword: String,
    onKeywordChange: (String) -> Unit,
    filterTab: BatchTrackFilterTab,
    onFilterTabChange: (BatchTrackFilterTab) -> Unit,
    counts: BatchFilterCounts,
    matchedCount: Int,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DesktopField(
                value = keyword,
                onValueChange = onKeywordChange,
                modifier = Modifier.weight(1f),
                placeholder = "搜索歌名或歌手",
                glyph = DesktopGlyph.Search,
                suffix = if (keyword.isNotBlank()) "匹配 $matchedCount 首" else null,
            )
            if (keyword.isNotBlank()) {
                DesktopIconButton("清除搜索", DesktopGlyph.Exit, { onKeywordChange("") })
            }
        }
        FlowRow(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BatchTrackFilterTab.entries.forEach { tab ->
                val count = counts.countFor(tab)
                val isFailedTab = tab == BatchTrackFilterTab.FAILED && count > 0
                BatchFilterChip(
                    label = "${tab.label} ($count)",
                    selected = filterTab == tab,
                    errorAccent = isFailedTab,
                    onClick = { onFilterTabChange(tab) },
                )
            }
        }
    }
}

@Composable
private fun BatchFilterChip(
    label: String,
    selected: Boolean,
    errorAccent: Boolean,
    onClick: () -> Unit,
) {
    val accent = if (errorAccent) SaltTheme.colors.error else SaltTheme.colors.highlight
    val fill by animateColorAsState(
        when {
            selected -> accent.copy(alpha = 0.14f)
            errorAccent -> SaltTheme.colors.error.copy(alpha = 0.08f)
            else -> Color.Transparent
        },
        tween(150),
        label = "filter chip fill",
    )
    val border by animateColorAsState(
        when {
            selected -> accent.copy(alpha = 0.65f)
            errorAccent -> SaltTheme.colors.error.copy(alpha = 0.35f)
            else -> SaltTheme.colors.stroke.copy(alpha = 0.7f)
        },
        tween(150),
        label = "filter chip border",
    )
    val ink by animateColorAsState(
        when {
            selected -> accent
            errorAccent -> SaltTheme.colors.error
            else -> SaltTheme.colors.subText
        },
        tween(150),
        label = "filter chip ink",
    )
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .clip(shape)
            .background(fill)
            .border(1.dp, border, shape)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            label,
            style = SaltTheme.textStyles.sub,
            color = ink,
            fontWeight = if (selected || errorAccent) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun BatchTrackListHeader(
    selectedCount: Int,
    total: Int,
    visibleSelectedCount: Int,
    visibleCount: Int,
    filtered: Boolean,
    editable: Boolean,
    active: Boolean,
    onClearFilter: () -> Unit,
    onToggleAll: () -> Unit,
) {
    val scopeSelected = if (filtered) visibleSelectedCount else selectedCount
    val scopeTotal = if (filtered) visibleCount else total
    val allSelected = scopeTotal > 0 && scopeSelected == scopeTotal
    val partial = scopeSelected in 1 until scopeTotal
    val filled = allSelected || partial
    val fill by animateColorAsState(if (filled) SaltTheme.colors.highlight else Color.Transparent, tween(160), label = "select all fill")
    val border by animateColorAsState(if (filled) SaltTheme.colors.highlight else SaltTheme.colors.subText, tween(160), label = "select all border")
    val checkMark by animateFloatAsState(if (allSelected) 1f else 0f, tween(160), label = "select all check")
    val partialMark by animateFloatAsState(if (partial) 1f else 0f, tween(160), label = "select all partial")
    val toggleEnabled = editable && scopeTotal > 0
    val rowAlpha by animateFloatAsState(if (toggleEnabled) 1f else .55f, tween(160), label = "select all alpha")

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showHint = maxWidth >= 520.dp
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.clip(SaltTheme.shapes.medium)
                    .toggleable(allSelected, enabled = toggleEnabled, role = Role.Checkbox, onValueChange = { onToggleAll() })
                    .alpha(rowAlpha)
                    .padding(end = 6.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier.size(18.dp).clip(CircleShape)
                        .background(fill)
                        .border(1.dp, border, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    DesktopIcon(
                        DesktopGlyph.Check,
                        SaltTheme.colors.onHighlight,
                        Modifier.size(13.dp).graphicsLayer { alpha = checkMark; scaleX = checkMark; scaleY = checkMark },
                    )
                    Box(
                        Modifier.width(8.dp).height(2.dp).clip(CircleShape)
                            .graphicsLayer { alpha = partialMark; scaleX = partialMark }
                            .background(SaltTheme.colors.onHighlight),
                    )
                }
                Text(
                    if (filtered) "当前已选 $visibleSelectedCount / $visibleCount 首（共选 $selectedCount 首）"
                    else "已选 $selectedCount / $total 首",
                    style = SaltTheme.textStyles.sub,
                )
                if (toggleEnabled) {
                    Crossfade(allSelected, animationSpec = tween(140), label = "select all label") { all ->
                        Text(
                            when {
                                filtered && all -> "取消当前"
                                filtered -> "全选当前"
                                all -> "取消全选"
                                else -> "全选"
                            },
                            color = SaltTheme.colors.subText,
                            style = SaltTheme.textStyles.sub,
                        )
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (filtered) {
                    Text(
                        "清除筛选",
                        Modifier.clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onClearFilter)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        color = SaltTheme.colors.highlight,
                        style = SaltTheme.textStyles.sub,
                    )
                }
                if (showHint) {
                    Crossfade(active, animationSpec = tween(160), label = "header hint") { running ->
                        Text(
                            if (running) "处理中已锁定勾选" else "状态 / 来源 · 精度",
                            color = if (running) SaltTheme.colors.highlight else SaltTheme.colors.subText,
                            style = SaltTheme.textStyles.sub,
                        )
                    }
                }
            }
        }
    }
}
