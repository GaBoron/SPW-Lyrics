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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import dev.gaboron.spwlyrics.application.LyricsBatchItemState
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph
import dev.gaboron.spwlyrics.integration.composeui.DesktopIcon
import dev.gaboron.spwlyrics.integration.composeui.EmptyWorkspace
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget
import dev.gaboron.spwlyrics.integration.workspace.LyricsListDivider
import dev.gaboron.spwlyrics.integration.workspace.LyricsSection

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun BatchTrackList(
    state: BatchProcessingState,
    selectedCount: Int,
    select: (String) -> Unit,
    selectAll: (Boolean) -> Unit,
    edit: (dev.gaboron.spwlyrics.domain.TrackQuery) -> Unit,
    modifier: Modifier,
) {
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val scrollbar = remember { MutableInteractionSource() }
    val following = rememberBatchAutoFollow(state, list, scrollbar)
    var cursor by remember { mutableStateOf(-1) }
    val total = state.snapshot.items.size
    LaunchedEffect(cursor) {
        if (cursor in state.keys.indices && list.layoutInfo.visibleItemsInfo.none { it.index == cursor }) {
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
                    BatchTrackListHeader(
                        selectedCount = selectedCount,
                        total = total,
                        editable = state.editable,
                        active = state.active,
                        onToggleAll = { selectAll(selectedCount < total) },
                    )
                    ItemDivider(startIndent = 0.dp)
                    Box(
                        Modifier.weight(1f).fillMaxWidth().then(following.modifier).focusRequester(focus).onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown || state.keys.isEmpty()) false else {
                                if (event.key in listOf(
                                        Key.DirectionDown, Key.DirectionUp, Key.PageDown, Key.PageUp,
                                        Key.MoveHome, Key.MoveEnd, Key.Spacebar,
                                    )
                                ) following.userInput()
                                when (event.key) {
                                    Key.DirectionDown -> { cursor = (cursor + 1).coerceAtMost(state.keys.lastIndex); true }
                                    Key.DirectionUp -> { cursor = (cursor - 1).coerceIn(0, state.keys.lastIndex); true }
                                    Key.Spacebar -> if (state.editable) { state.keys.getOrNull(cursor)?.let(select); true } else false
                                    else -> false
                                }
                            }
                        }.focusable()
                    ) {
                        LazyColumn(Modifier.fillMaxSize().padding(end = 12.dp), state = list, contentPadding = PaddingValues(4.dp)) {
                            itemsIndexed(state.snapshot.items, key = { index, _ -> "$index:${state.keys[index]}" }) { index, item ->
                                val target = if (index == 0) Modifier.tutorialTarget(BatchTutorialTarget.TRACKS) else Modifier
                                Column(target.animateItem()) {
                                    BatchTrackRow(
                                        item,
                                        state.keys[index] in state.selectedKeys,
                                        cursor == index || item.state == LyricsBatchItemState.SEARCHING,
                                        state.editable,
                                        { edit(item.query) },
                                    ) {
                                        focus.requestFocus()
                                        cursor = index
                                        select(state.keys[index])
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

@Composable
private fun BatchTrackListHeader(
    selectedCount: Int,
    total: Int,
    editable: Boolean,
    active: Boolean,
    onToggleAll: () -> Unit,
) {
    val allSelected = total > 0 && selectedCount == total
    val partial = selectedCount in 1 until total
    val filled = allSelected || partial
    val fill by animateColorAsState(if (filled) SaltTheme.colors.highlight else Color.Transparent, tween(160), label = "select all fill")
    val border by animateColorAsState(if (filled) SaltTheme.colors.highlight else SaltTheme.colors.subText, tween(160), label = "select all border")
    val checkMark by animateFloatAsState(if (allSelected) 1f else 0f, tween(160), label = "select all check")
    val partialMark by animateFloatAsState(if (partial) 1f else 0f, tween(160), label = "select all partial")
    val rowAlpha by animateFloatAsState(if (editable) 1f else .55f, tween(160), label = "select all alpha")

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showHint = maxWidth >= 460.dp
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.clip(SaltTheme.shapes.medium)
                    .toggleable(allSelected, enabled = editable, role = Role.Checkbox, onValueChange = { onToggleAll() })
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
                Text("已选 $selectedCount / $total 首", style = SaltTheme.textStyles.sub)
                if (editable) {
                    Crossfade(allSelected, animationSpec = tween(140), label = "select all label") { all ->
                        Text(
                            if (all) "取消全选" else "全选",
                            color = SaltTheme.colors.subText,
                            style = SaltTheme.textStyles.sub,
                        )
                    }
                }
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
