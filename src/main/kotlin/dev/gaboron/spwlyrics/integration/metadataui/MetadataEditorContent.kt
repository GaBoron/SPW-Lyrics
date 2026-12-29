package dev.gaboron.spwlyrics.integration.metadataui

import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget

import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.*
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*
import dev.gaboron.spwlyrics.integration.timingui.LyricsTimingController

@Composable
internal fun MetadataEditorContent(controller: MetadataEditorController, timing: LyricsTimingController,
    view: MetadataLyricsView, selectView: (MetadataLyricsView) -> Unit, tutorial: MetadataTutorialStep? = null) {
    val state = controller.state
    val importing = state.onlineImport != null
    val shownView = tutorial?.view ?: view
    val focused = shownView == MetadataLyricsView.TIMING && !importing
    var page by rememberSaveable { mutableStateOf(0) }
    var importPage by rememberSaveable { mutableStateOf(1) }
    var metadataExpanded by rememberSaveable { mutableStateOf(true) }
    val shownPage = tutorial?.let { if (it.fields) 0 else 1 } ?: page
    LaunchedEffect(state.importId) { importPage = 1 }
    val gap by animateDpAsState(if (focused) 4.dp else 16.dp, tween(220), label = "editor density")
    val paneGap by animateDpAsState(if (focused) 0.dp else 12.dp, tween(220), label = "editor pane gap")
    Column(Modifier.fillMaxSize().onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.isCtrlPressed && it.key == Key.S) { controller.save(); true }
        else if (it.type == KeyEventType.KeyDown && it.key == Key.F5) { controller.reload(); true }
        else false
    }, verticalArrangement = Arrangement.spacedBy(gap)) {
        AnimatedVisibility(!focused, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            MetadataFileBar(controller)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth >= 1000.dp
            val importWidth = (maxWidth - 24.dp) / 2
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(paneGap)) {
                AnimatedVisibility(!wide && !focused, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                    if (importing) LyricsTabs(listOf("当前草稿", "在线元数据"), importPage, { importPage = it })
                    else LyricsTabs(listOf("歌曲信息", "内嵌歌词"), shownPage, { page = it })
                }
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    AnimatedVisibility(wide && !focused, enter = fadeIn() + expandHorizontally(), exit = fadeOut() + shrinkHorizontally()) {
                        Row {
                            MetadataSidebar(controller, metadataExpanded || tutorial?.fields == true, { metadataExpanded = it }, Modifier.fillMaxHeight(),
                                importWidth = if (importing) importWidth else null)
                            Spacer(Modifier.width(24.dp))
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (wide || focused) {
                            MetadataContentTransition(state.onlineImport, Modifier.fillMaxSize(), contentKey = { it != null }) { pending ->
                                if (pending != null) MetadataImportPanel(controller, pending, Modifier.fillMaxSize())
                                else MetadataLyricsPanel(controller, timing, shownView, { page = 1; selectView(it) }, Modifier.fillMaxSize())
                            }
                        } else MetadataContentTransition(state.onlineImport, Modifier.fillMaxSize(), contentKey = { it != null }) { pending ->
                            if (pending != null) LyricsPageTransition(importPage, { it }, Modifier.fillMaxSize()) { selected ->
                                if (selected == 0) MetadataFieldsPanel(controller, Modifier.fillMaxSize(), includeLyrics = true)
                                else MetadataImportPanel(controller, pending, Modifier.fillMaxSize())
                            } else LyricsPageTransition(shownPage, { it }, Modifier.fillMaxSize()) { selected ->
                                if (selected == 0) MetadataFieldsPanel(controller, Modifier.fillMaxSize())
                                else MetadataLyricsPanel(controller, timing, shownView, { page = 1; selectView(it) }, Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
        MetadataEditorActions(controller, focused) {
            importPage = 0
            page = 1
            controller.applyImport()
        }
    }
}

@Composable
private fun MetadataFileBar(controller: MetadataEditorController) {
    val state = controller.state
    BoxWithConstraints(Modifier.fillMaxWidth().tutorialTarget(MetadataTutorialTarget.FILE)) {
        val stacked = maxWidth < 640.dp
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DesktopButton("打开歌曲", controller::openFile, enabled = !state.busy, glyph = DesktopGlyph.Library)
                    DesktopButton("读取当前歌曲", controller::current, enabled = !state.busy, loading = state.busy)
                    DesktopButton("重新读取", controller::reload, enabled = state.loaded != null && !state.busy, glyph = DesktopGlyph.Refresh)
                }
                if (!stacked) MetadataFileSummary(state, Modifier.weight(1f))
            }
            if (stacked) MetadataFileSummary(state, Modifier.fillMaxWidth())
            if (state.error) LyricsStatus(state.status, error = true)
        }
    }
}

@Composable
private fun MetadataFileSummary(state: MetadataEditorState, modifier: Modifier) {
    val path = state.loaded?.path
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.dirty) Text("未保存", color = SaltTheme.colors.highlight, style = SaltTheme.textStyles.sub)
        if (path != null) {
            Box(Modifier.weight(1f, fill = false)) {
                DesktopTooltip(path.toString()) {
                    Text(path.fileName.toString(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (!state.error && state.status.isNotBlank()) {
            Box(Modifier.weight(2f)) {
                DesktopTooltip(state.status) {
                    Text(state.status, color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun MetadataDiscardDialog(controller: MetadataEditorController) {
    val state = controller.state
    if (state.pendingDiscard == null || state.pendingWrite != null) return
    DesktopDialog(controller::cancelDiscard) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("有未保存的修改")
            Text(state.loaded?.path?.fileName?.toString().orEmpty())
            Text(if (state.onlineImport != null) "当前正在确认导入。返回编辑页完成或取消导入后，可保存草稿。"
                else "保存后继续，或放弃本次修改；继续编辑会取消离开。")
            (state.previewError ?: state.status.takeIf { state.error })?.let { LyricsStatus(it, true) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.onlineImport == null) DesktopButton("保存并继续", controller::saveAndContinue, enabled = state.canSaveAndContinue,
                    loading = state.busy, primary = true)
                DesktopButton("放弃修改", controller::discard, enabled = !state.busy)
                DesktopButton("继续编辑", controller::cancelDiscard, enabled = !state.busy)
            }
        }
    }
}
