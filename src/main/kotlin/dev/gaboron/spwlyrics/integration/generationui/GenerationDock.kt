package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.integration.composeui.DesktopButton
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph
import dev.gaboron.spwlyrics.integration.hostui.WorkspaceInputSurface
import dev.gaboron.spwlyrics.integration.workspace.LyricsDisclosure
import dev.gaboron.spwlyrics.integration.workspace.LyricsStatus
import dev.gaboron.spwlyrics.integration.workspace.LyricsToolPage
import dev.gaboron.spwlyrics.integration.workspace.LyricsWorkspace

/** Lives outside the workspace transition, above the reserved player controls. */
internal fun LyricsWorkspace.dockTitle(): String? {
    val controller = generation
    val state = controller.state
    val background = controller.background
    val notice = background.notice
    val drafts = background.drafts
    val active = session
    if (active?.timingFocused == true && state.single && drafts.isEmpty() &&
        state.editorPath == active.timing.audioPath?.toString() && state.editorPath != null) return null
    return when {
        state.phase == GenerationPhase.CONFIRM -> null
        state.phase == GenerationPhase.PREPARING -> "准备模型"
        state.paused -> "打轴已暂停"
        state.phase == GenerationPhase.GENERATING -> "批量打轴 · ${state.completed}/${state.completed + state.remaining}"
        state.phase == GenerationPhase.EDITING -> state.line?.let { "打轴 · ${it.index + 1}/${it.count} 行" } ?: "自动打轴"
        notice?.failed == true -> "打轴异常"
        drafts.isNotEmpty() -> "待校对 · ${drafts.size}"
        notice != null -> "打轴消息"
        else -> null
    }
}

@Composable
internal fun GenerationDock(workspace: LyricsWorkspace, title: String, modifier: Modifier) {
    val controller = workspace.generation
    val state = controller.state
    val background = controller.background
    val notice = background.notice
    val drafts = background.drafts
    val running = state.phase == GenerationPhase.PREPARING || state.phase == GenerationPhase.EDITING ||
        state.phase == GenerationPhase.GENERATING || state.paused
    var expanded by remember { mutableStateOf(false) }
    Column(modifier.padding(start = 16.dp, end = 20.dp, top = 12.dp, bottom = 112.dp),
        horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LyricsDisclosure(expanded, Modifier.weight(1f, fill = false), Alignment.Bottom) {
            val shape = RoundedCornerShape(18.dp)
            WorkspaceInputSurface(Modifier.width(440.dp).shadow(10.dp, shape)
                .background(SaltTheme.colors.popup, shape).border(1.dp, SaltTheme.colors.stroke, shape)) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("后台打轴")
                    if (running) {
                        if (state.single) state.editorPath?.let {
                            Text(it.substringAfterLast('/').substringAfterLast('\\'), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, style = SaltTheme.textStyles.sub)
                        }
                        GenerationFeedback(controller)
                    } else if (notice != null) {
                        LyricsStatus(notice.message, notice.failed)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (notice.batch) DesktopButton("批量管理", {
                                workspace.open(LyricsToolPage.BATCH)
                                expanded = false
                            })
                            DesktopButton("知道了", background::dismiss)
                        }
                    }
                    if (drafts.isNotEmpty()) {
                        Text("独立草稿保留至 SPW 退出，请打开校对并保存。", style = SaltTheme.textStyles.sub)
                        for (draft in drafts) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(draft.audio.fileName.toString(), Modifier.weight(1f), maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                DesktopButton("打开草稿", {
                                    workspace.openDraft(draft)
                                    expanded = false
                                }, enabled = !state.busy)
                            }
                        }
                    }
                }
            }
        }
        DesktopButton(if (expanded) "收起" else title, { expanded = !expanded },
            primary = true, glyph = if (expanded) DesktopGlyph.Dropdown else DesktopGlyph.Waveform)
    }
}
