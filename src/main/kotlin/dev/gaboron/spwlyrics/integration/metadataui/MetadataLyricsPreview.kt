package dev.gaboron.spwlyrics.integration.metadataui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import dev.gaboron.spwlyrics.domain.LyricsDiff
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*

@Composable
internal fun MetadataLyricsPreview(state: MetadataEditorState) {
    val mode = when { state.previewError != null -> 0; state.preview != null -> 1; state.validating -> 2; else -> 3 }
    LyricsTransition(mode, Modifier.fillMaxSize()) { page ->
        when (page) {
            0 -> EmptyWorkspace("歌词无法预览", "回到编辑原文检查格式", glyph = DesktopGlyph.Lyrics)
            1 -> LyricsDocumentPreview(state.preview?.lines.orEmpty(), state.previewMainAgent, state.loaded?.path, Modifier.fillMaxSize())
            2 -> EmptyWorkspace("正在解析歌词", loading = true)
            else -> EmptyWorkspace("尚无内嵌歌词", "导入歌词文件或从搜索结果写入", glyph = DesktopGlyph.Lyrics)
        }
    }
}

@Composable
internal fun MetadataLyricsDiff(state: MetadataEditorState) {
    val diff = remember(state.originalPreview, state.originalMainAgent, state.preview, state.previewMainAgent) {
        if (state.originalPreview == null && state.preview == null) null
        else LyricsDiff.compare(state.originalPreview, state.preview, state.originalMainAgent, state.previewMainAgent)
    }
    val mode = when {
        state.loaded == null -> 0
        state.previewError != null -> 1
        state.validating -> 2
        diff == null -> 3
        else -> 4
    }
    LyricsTransition(mode, Modifier.fillMaxSize()) { page ->
        when (page) {
            0 -> EmptyWorkspace("尚未读取歌曲", "打开歌曲或读取当前歌曲后可对比歌词差异", glyph = DesktopGlyph.Lyrics)
            1 -> EmptyWorkspace("当前草稿歌词无法解析", "回到编辑原文修正格式后再对比", glyph = DesktopGlyph.Lyrics)
            2 -> EmptyWorkspace("正在解析歌词", loading = true)
            3 -> EmptyWorkspace("暂无可对比的歌词", "修改或导入歌词后可在此查看语义差异", glyph = DesktopGlyph.Lyrics)
            else -> LyricsDiffView(
                diff = diff!!,
                resetKey = state.loaded?.path,
                modifier = Modifier.fillMaxSize(),
                oldLabel = "文件内原歌词",
                newLabel = "当前草稿",
                noChangesDetail = if (state.lyricsChanged) "仅格式或空白字符变化，解析后的歌词内容一致。" else "当前草稿与文件内原歌词一致。",
            )
        }
    }
}
