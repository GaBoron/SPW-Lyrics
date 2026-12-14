package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*

/** Selecting a row previews it; checkboxes alone control a multi-song job. */
@Composable
internal fun GenerationTrackList(state: GenerationState, checked: Set<String>, check: (Set<String>) -> Unit,
    preview: (TrackQuery) -> Unit, modifier: Modifier) {
    var filter by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    val tracks = remember(state.tracks, filter) {
        val query = filter.trim()
        if (query.isEmpty()) state.tracks else state.tracks.filter { track ->
            track.title.contains(query, ignoreCase = true) || track.artists.any { it.contains(query, ignoreCase = true) }
        }
    }
    val editable = !state.busy && !state.paused
    val allChecked = remember(tracks, checked) { tracks.isNotEmpty() && tracks.all { it.path in checked } }
    LaunchedEffect(filter) { list.scrollToItem(0) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DesktopField(filter, { filter = it }, Modifier.weight(1f), placeholder = "搜索歌名或歌手", glyph = DesktopGlyph.Search)
            DesktopButton(if (allChecked) "取消全选" else if (filter.isBlank()) "全选" else "全选结果", {
                val visible = tracks.mapTo(mutableSetOf()) { it.path }
                check(if (allChecked) checked - visible else checked + visible)
            }, enabled = editable && tracks.isNotEmpty())
            if (checked.isNotEmpty()) DesktopButton("清空选择", { check(emptySet()) }, enabled = editable)
        }
        LyricsSection(Modifier.weight(1f).fillMaxWidth()) {
            if (state.tracks.isEmpty()) {
                if (state.phase == GenerationPhase.LOADING) EmptyWorkspace("正在读取音乐库", loading = true)
                else EmptyWorkspace("没有可用的本地歌曲", "在 SPW 扫描歌曲后刷新音乐库", glyph = DesktopGlyph.Library)
            } else if (tracks.isEmpty()) EmptyWorkspace("没有匹配的歌曲", "试试其他歌名或歌手")
            else Box(Modifier.fillMaxSize()) {
                LazyColumn(Modifier.fillMaxSize().padding(end = 12.dp), state = list, contentPadding = PaddingValues(4.dp)) {
                    items(tracks, key = { it.path }) { track ->
                        val key = remember(track) { track.key }
                        val status = state.statuses[key]
                        val selected = track.path == state.selected?.path
                        val marked = track.path in checked
                        Column(Modifier.animateItem()) {
                            Row(Modifier.fillMaxWidth().lyricsSelection(selected || status == GenerationStatus.RUNNING)
                                .selectable(selected, enabled = editable) { preview(track) }
                                .heightIn(min = SaltTheme.dimens.item).padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                DesktopCheck(marked, { check(if (marked) checked - track.path else checked + track.path) }, editable,
                                    modifier = Modifier.semantics { contentDescription = "选择 ${track.title}" })
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(track.artists.joinToString(" / ").ifBlank { track.album.ifBlank { track.path } },
                                        color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (status != null) GenerationTrackStatus(status)
                            }
                            LyricsListDivider()
                        }
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun GenerationTrackStatus(status: GenerationStatus) {
    LyricsTransition(status) {
        Text(when (it) {
            GenerationStatus.QUEUED -> "等待中"
            GenerationStatus.RUNNING -> "生成中"
            GenerationStatus.GENERATED -> "待校对"
            GenerationStatus.SAVED -> "已写入"
            GenerationStatus.FAILED -> "生成失败"
            GenerationStatus.SKIPPED -> "已跳过"
        }, style = SaltTheme.textStyles.sub, color = when (it) {
            GenerationStatus.FAILED -> SaltTheme.colors.error
            GenerationStatus.RUNNING, GenerationStatus.GENERATED -> SaltTheme.colors.highlight
            else -> SaltTheme.colors.subText
        })
    }
}
