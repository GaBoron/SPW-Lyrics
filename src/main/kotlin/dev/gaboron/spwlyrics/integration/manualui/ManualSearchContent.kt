package dev.gaboron.spwlyrics.integration.manualui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget

@Composable
internal fun ManualSearchContent(controller: ManualSearchController, tutorial: ManualTutorialStep? = null) {
    val state = controller.state
    val searchFocus = remember { FocusRequester() }
    var detail by rememberSaveable { mutableStateOf(false) }
    val shownDetail = tutorial?.preview ?: detail
    Column(Modifier.fillMaxSize().onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown) false else when {
            it.isCtrlPressed && it.key == Key.F -> { searchFocus.requestFocus(); true }
            it.isCtrlPressed && it.key == Key.Enter -> { controller.apply(); true }
            it.key == Key.F5 -> { controller.refreshTrack(); true }
            else -> false
        }
    }, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ManualSearchToolbar(controller, searchFocus)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth >= 900.dp
            if (wide) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                ManualCandidateList(state, { controller.select(it); detail = true }, controller::sort, Modifier.weight(1f).fillMaxHeight())
                ManualPreviewContent(controller, Modifier.weight(1.05f).fillMaxHeight(), tutorial)
            } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LyricsTabs(listOf("搜索结果", "歌词预览"), if (shownDetail) 1 else 0, { detail = it == 1 })
                LyricsPageTransition(shownDetail, { if (it) 1 else 0 }, Modifier.weight(1f).fillMaxWidth()) { preview ->
                    if (preview) ManualPreviewContent(controller, Modifier.fillMaxSize(), tutorial)
                    else ManualCandidateList(state, { controller.select(it); detail = true }, controller::sort, Modifier.fillMaxSize())
                }
            }
        }
        val importTiming = state.importTiming
        if (importTiming != null) LyricsActionBar {
            val document = state.document
            val lines = document?.lines.orEmpty().filter { !it.background && !it.sourceCredit && it.text.isNotBlank() }
            val timed = lines.isNotEmpty() && lines.all { it.startMs != null } && document?.isInstrumental == false
            if (document != null && !timed) LyricsStatus("这份歌词缺少逐行时间，请换一个结果。")
            DesktopButton("导入到打轴草稿", { document?.let(importTiming) }, enabled = timed && !state.busy, primary = true)
        } else LyricsActionBar {
            DesktopButton("恢复自动匹配", controller::useAutomatic, Modifier.tutorialTarget(ManualTutorialTarget.RECOVERY), enabled = state.canMutate)
            DesktopButton("切回本地歌词", controller::useLocal, enabled = state.canMutate)
            DesktopButton("应用元数据", controller::editMetadata, Modifier.tutorialTarget(ManualTutorialTarget.IMPORT), enabled = !state.busy && state.selected != null)
            ManualApplyLyrics(controller)
        }
    }
}

@Composable
private fun ManualPreviewContent(controller: ManualSearchController, modifier: Modifier, tutorial: ManualTutorialStep?) {
    val state = controller.state
    BoxWithConstraints(modifier) {
        val metadataHeight = ((maxHeight - 160.dp) / 2).coerceIn(48.dp, 240.dp)
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ManualLyricsPreview(state, Modifier.weight(1f).fillMaxWidth().tutorialTarget(ManualTutorialTarget.PREVIEW))
            ManualMetadataViewer(state, metadataHeight, forceExpanded = tutorial == ManualTutorialStep.METADATA)
            ManualDelayEditor(state, controller, forceExpanded = tutorial == ManualTutorialStep.DELAY)
        }
    }
}
