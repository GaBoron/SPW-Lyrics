package dev.gaboron.spwlyrics.integration.timingui

import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.*
import com.moriafly.salt.ui.popup.PopupActionMenu
import dev.gaboron.spwlyrics.domain.TimingCommand
import dev.gaboron.spwlyrics.domain.TimingMark
import dev.gaboron.spwlyrics.domain.TimingSplit
import dev.gaboron.spwlyrics.domain.TimingTextFormat
import dev.gaboron.spwlyrics.integration.composeui.DesktopButton
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph
import dev.gaboron.spwlyrics.integration.composeui.DesktopIconButton

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun TimingCaptureControls(controller: LyricsTimingController, keyboard: Boolean, focus: () -> Unit,
    openSettings: () -> Unit, follow: Boolean, toggleFollow: () -> Unit,
    spectrum: Boolean, toggleSpectrum: () -> Unit) {
    val state = controller.state
    val shortcuts = controller.controls
    var expanded by remember { mutableStateOf(false) }
    var splitting by remember { mutableStateOf(false) }
    var formatting by remember { mutableStateOf(false) }
    val canEditText = state.lines.isNotEmpty() && !state.busy && !state.preparing
    ItemContainer {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val capture: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TimingMarkButton("${shortcuts.shortcut(TimingCommand.START).label} 词首", TimingMark.START, controller)
                    TimingMarkButton("${shortcuts.shortcut(TimingCommand.CONNECT).label} 连续轴", TimingMark.CONNECT, controller)
                    TimingMarkButton("${shortcuts.shortcut(TimingCommand.END).label} 词尾", TimingMark.END, controller)
                    Spacer(Modifier.width(8.dp))
                    DesktopButton(if (keyboard) "键盘已启用" else "启用键盘", focus, primary = keyboard)
                    Spacer(Modifier.width(8.dp))
                    DesktopIconButton("撤销（${shortcuts.shortcut(TimingCommand.UNDO).label}）", DesktopGlyph.Undo, {
                        controller.undo()
                        focus()
                    }, enabled = state.canUndo && !state.busy)
                    DesktopIconButton("重做（${shortcuts.shortcut(TimingCommand.REDO).label}）", DesktopGlyph.Redo, {
                        controller.undo(redoing = true)
                        focus()
                    }, enabled = state.canRedo && !state.busy)
                }
            }
            val options: @Composable () -> Unit = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    controller.generation?.let { generation ->
                        val enabled = controller.canStartTiming && !generation.state.busy && !generation.state.paused
                        DesktopButton("自动打轴", controller::autoTime, enabled = enabled, glyph = DesktopGlyph.Waveform)
                        DesktopButton("手动搜索歌词", controller::searchTimingLyrics, enabled = enabled, glyph = DesktopGlyph.Search)
                    }
                    Box {
                        DesktopButton("分词", { splitting = true }, enabled = canEditText, glyph = DesktopGlyph.Chevron)
                        PopupActionMenu(splitting && canEditText, { splitting = false }) {
                            TimingSplit.entries.forEach { mode ->
                                item(text = { Text(mode.label) }, onClick = {
                                    controller.prepare(mode)
                                    focus()
                                })
                            }
                        }
                    }
                    Box {
                        DesktopButton("文本格式", { formatting = true }, enabled = canEditText, glyph = DesktopGlyph.Chevron)
                        PopupActionMenu(formatting && canEditText, { formatting = false }) {
                            TimingTextFormat.entries.forEach { format ->
                                item(text = { Text(format.label) }, onClick = {
                                    controller.format(format)
                                    focus()
                                })
                            }
                        }
                    }
                    DesktopButton("频谱", toggleSpectrum, primary = spectrum, enabled = controller.audioPath != null)
                    DesktopButton(if (follow) "跟随播放" else "跟随所选", toggleFollow, primary = !follow)
                    Box {
                        DesktopButton("更多", { expanded = true })
                        PopupActionMenu(expanded, { expanded = false }) {
                            item(text = { Text("定位所选词") }, onClick = { controller.seekToCursor() },
                                enabled = state.available && state.cursor != null && !state.busy)
                            item(text = { Text("跳过本句") }, onClick = { controller.skipLine() },
                                enabled = state.cursor != null && !state.busy)
                            item(text = { Text("恢复 1×") }, onClick = { controller.rate(1f) },
                                enabled = state.available && !state.busy)
                        }
                    }
                    DesktopButton("打轴设置", openSettings)
                }
            }
            dev.gaboron.spwlyrics.integration.workspace.LyricsLayoutTransition(maxWidth >= 1240.dp) { wide ->
                if (wide) JustifiedRow(startContent = capture, endContent = options, verticalAlignment = Alignment.CenterVertically)
                else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    capture()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { options() }
                }
            }
        }
    }
}

@Composable
private fun TimingMarkButton(text: String, mark: TimingMark, controller: LyricsTimingController) {
    val enabled = controller.state.canRecord
    DesktopButton(text, { controller.click(mark) }, Modifier.pointerInput(controller, mark, enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            controller.press(mark)
            if (waitForUpOrCancellation(pass = PointerEventPass.Initial) == null) controller.cancelPress(mark)
        }
    }, enabled = enabled, primary = mark == TimingMark.CONNECT)
}
