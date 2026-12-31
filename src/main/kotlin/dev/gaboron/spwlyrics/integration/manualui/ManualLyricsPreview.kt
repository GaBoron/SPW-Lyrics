package dev.gaboron.spwlyrics.integration.manualui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.gaboron.spwlyrics.codec.LyricsTimingOffset
import dev.gaboron.spwlyrics.domain.LyricsDiff
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*

@Composable
internal fun ManualLyricsPreview(state: ManualSearchState, modifier: Modifier) {
    val shiftedDocument = remember(state.document, state.delayValue, state.savedDelay) {
        state.document?.let { LyricsTimingOffset.shift(it, state.delayValue ?: state.savedDelay) }
    }
    val lines = shiftedDocument?.lines.orEmpty()
    val canDiff = !state.metadataOnly && state.currentDocument != null && shiftedDocument != null && !state.previewing
    var viewMode by remember(state.query) { mutableStateOf(0) }
    val activeView = if (canDiff) viewMode else 0
    LyricsSection(modifier) {
        LyricsSectionTitle("歌词预览")
        LyricsDisclosure(canDiff) {
            LyricsTabs(listOf("歌词预览", "差异对比"), activeView, { viewMode = it }, compact = true)
        }
        val mode = when { state.selected == null -> 0; state.previewing -> 1; lines.isEmpty() -> 2; activeView == 1 -> 4; else -> 3 }
        LyricsPageTransition(mode, { if (it == 4) 1 else 0 }, Modifier.weight(1f).fillMaxWidth()) { page ->
            when (page) {
                0 -> EmptyWorkspace("选择一份歌词预览", "在搜索结果中选择歌曲", glyph = DesktopGlyph.Lyrics)
                1 -> EmptyWorkspace("正在加载歌词", loading = true)
                2 -> if (state.selected?.candidate?.source?.hasLyrics == false) {
                    EmptyWorkspace("此来源提供歌曲元数据", "点击“应用元数据”查看并选择字段", glyph = DesktopGlyph.Lyrics)
                } else EmptyWorkspace("这份歌词没有可预览内容", "仍可点击“应用元数据”读取歌曲信息", glyph = DesktopGlyph.Lyrics)
                4 -> {
                    val diff = remember(state.currentDocument, state.currentMainAgent, shiftedDocument, state.previewMainAgent) {
                        LyricsDiff.compare(
                            oldDocument = state.currentDocument,
                            newDocument = shiftedDocument,
                            oldMainAgent = state.currentMainAgent,
                            newMainAgent = state.previewMainAgent,
                        )
                    }
                    LyricsDiffView(
                        diff = diff,
                        resetKey = state.selected,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
                        oldLabel = "当前播放歌词",
                        newLabel = state.selected?.candidate?.source?.displayName ?: "候选歌词",
                        noChangesDetail = "候选歌词与当前播放歌词的解析内容一致。",
                    )
                }
                else -> LyricsDocumentPreview(lines, state.previewMainAgent, state.selected, Modifier.fillMaxSize())
            }
        }
    }
}
