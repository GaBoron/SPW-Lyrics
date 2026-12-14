package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*

@Composable
internal fun GenerationTrackList(
    state: GenerationState,
    filter: String,
    updateFilter: (String) -> Unit,
    list: LazyListState,
    preview: (TrackQuery) -> Unit,
    modifier: Modifier,
) {
    val tracks = remember(state.tracks, filter) {
        val query = filter.trim()
        if (query.isEmpty()) state.tracks else state.tracks.filter { track ->
            track.title.contains(query, ignoreCase = true) || track.artists.any { it.contains(query, ignoreCase = true) }
        }
    }
    val editable = !state.busy && !state.paused
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DesktopField(filter, {
            updateFilter(it)
            list.requestScrollToItem(0)
        }, Modifier.fillMaxWidth(), placeholder = "搜索歌名或歌手", glyph = DesktopGlyph.Search)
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
                        Column(Modifier.animateItem()) {
                            Row(Modifier.fillMaxWidth().lyricsSelection(selected || status == GenerationStatus.RUNNING)
                                .selectable(selected, enabled = editable) { preview(track) }
                                .heightIn(min = SaltTheme.dimens.item).padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
