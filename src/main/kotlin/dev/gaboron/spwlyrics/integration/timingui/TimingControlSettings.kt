package dev.gaboron.spwlyrics.integration.timingui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.*
import dev.gaboron.spwlyrics.domain.TimingCommand
import dev.gaboron.spwlyrics.domain.TimingControls
import dev.gaboron.spwlyrics.domain.TimingShortcut
import dev.gaboron.spwlyrics.integration.composeui.DesktopButton
import dev.gaboron.spwlyrics.integration.workspace.LyricsStatus
import java.awt.event.KeyEvent

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun TimingControlSettings(controller: LyricsTimingController) {
    val controls = controller.controls
    var editing by remember { mutableStateOf<TimingCommand?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by remember(editing) { mutableStateOf<Pair<Int, TimingShortcut>?>(null) }
    fun save(change: () -> TimingControls) {
        error = runCatching { controller.changeControls(change()) }.exceptionOrNull()?.message
    }

    TimingKeyDispatch(editing != null, onWindowLost = { pending = null }) { event ->
        val command = editing
        if (command == null) false else {
            when (event.id) {
                KeyEvent.KEY_PRESSED -> {
                    if (event.keyCode !in modifierKeys && pending == null) {
                        pending = event.keyCode to (event.timingShortcut() ?: TimingShortcut(KeyEvent.VK_UNDEFINED))
                    }
                }
                KeyEvent.KEY_RELEASED -> {
                    val shortcut = pending?.takeIf { it.first == event.keyCode }?.second
                    if (shortcut != null) {
                        if (shortcut.code != KeyEvent.VK_ESCAPE) save { controller.controls.bind(command, shortcut) }
                        pending = null
                        editing = null
                    }
                }
            }
            true
        }
    }

    RoundedColumn(paddingValues = PaddingValues(0.dp)) {
        TimingChoiceItem("快进快退步长", TimingControls.steps, controls.stepMs, TimingControls::formatStep,
            { step -> save { controller.controls.copy(stepMs = step) } }, editing == null)
        ItemDivider()
        ItemContainer {
            JustifiedRow(startContent = { Text("打轴快捷键") }, endContent = {
                DesktopButton("恢复默认键位", { save { controller.controls.copy(shortcuts = emptyMap()) } },
                    enabled = editing == null && controls.shortcuts.isNotEmpty())
            }, verticalAlignment = Alignment.CenterVertically)
        }
        ItemTip("点击键位后按新键。支持 Ctrl 和 Shift 组合，Esc 取消。快捷键在歌词区获得焦点时生效。")
        error?.let { ItemContainer { LyricsStatus(it, error = true) } }
        for (command in TimingCommand.entries) {
            ItemContainer {
                JustifiedRow(startContent = { Text(command.label) }, endContent = {
                    DesktopButton(if (editing == command) "按下新键…" else controls.shortcut(command).label, {
                        editing = if (editing == command) null else command
                        error = null
                    })
                }, verticalAlignment = Alignment.CenterVertically)
            }
        }
    }
}

private val modifierKeys = setOf(KeyEvent.VK_CONTROL, KeyEvent.VK_SHIFT, KeyEvent.VK_ALT, KeyEvent.VK_ALT_GRAPH, KeyEvent.VK_META)
