package dev.gaboron.spwlyrics.integration.timingui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import dev.gaboron.spwlyrics.domain.TimingCommand
import dev.gaboron.spwlyrics.domain.TimingMark
import dev.gaboron.spwlyrics.domain.TimingShortcut
import java.awt.KeyboardFocusManager
import java.awt.KeyEventDispatcher
import java.awt.event.KeyEvent
import java.beans.PropertyChangeListener

internal fun KeyEvent.timingShortcut(): TimingShortcut? =
    if (isAltDown || isMetaDown || isAltGraphDown) null else TimingShortcut(keyCode, isControlDown, isShiftDown)

/** Dispatch before the host's Compose shortcuts, only while this part of the workspace has focus. */
@Composable
internal fun TimingKeyDispatch(enabled: Boolean, onWindowLost: () -> Unit = {}, onEvent: (KeyEvent) -> Boolean) {
    val current = rememberUpdatedState(onEvent)
    val lost = rememberUpdatedState(onWindowLost)
    DisposableEffect(enabled) {
        val manager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val window = manager.focusedWindow
        val dispatcher = KeyEventDispatcher { event ->
            if (!enabled || window == null || manager.focusedWindow !== window || event.isConsumed) false
            else current.value(event).also { if (it) event.consume() }
        }
        val focusListener = PropertyChangeListener {
            if (it.oldValue === window && it.newValue !== window) lost.value()
        }
        if (enabled && window != null) {
            manager.addKeyEventDispatcher(dispatcher)
            manager.addPropertyChangeListener("focusedWindow", focusListener)
        }
        onDispose {
            manager.removeKeyEventDispatcher(dispatcher)
            manager.removePropertyChangeListener("focusedWindow", focusListener)
        }
    }
}

/** Holds the original action until release, independent of modifiers changing during the press. */
internal class TimingKeyboard(private val controller: LyricsTimingController) {
    private data class Press(val command: TimingCommand, val character: Char)
    private val held = mutableMapOf<Int, Press>()

    fun event(event: KeyEvent): Boolean {
        when (event.id) {
            KeyEvent.KEY_TYPED -> return held.values.any {
                it.character != KeyEvent.CHAR_UNDEFINED && it.character == event.keyChar
            }
            KeyEvent.KEY_RELEASED -> {
                val press = held.remove(event.keyCode) ?: return false
                press.command.mark?.let(controller::release)
                if (press.command == TimingCommand.PLAY_PAUSE) controller.playPause()
                return true
            }
            KeyEvent.KEY_PRESSED -> {
                if (event.keyCode in held) return true
                val shortcut = event.timingShortcut() ?: return false
                val command = controller.controls.command(shortcut) ?: return false
                held[event.keyCode] = Press(command, event.keyChar)
                execute(command)
                return true
            }
            else -> return false
        }
    }

    private fun execute(command: TimingCommand) {
        when (command) {
            TimingCommand.START -> controller.press(TimingMark.START)
            TimingCommand.CONNECT -> controller.press(TimingMark.CONNECT)
            TimingCommand.END -> controller.press(TimingMark.END)
            TimingCommand.PREVIOUS_WORD -> controller.move(-1)
            TimingCommand.NEXT_WORD -> controller.move(1)
            TimingCommand.PREVIOUS_LINE -> controller.moveLine(-1)
            TimingCommand.NEXT_LINE -> controller.moveLine(1)
            TimingCommand.SEEK_PREVIOUS_WORD -> controller.move(-1, seek = true)
            TimingCommand.SEEK_NEXT_WORD -> controller.move(1, seek = true)
            TimingCommand.LINE_START -> controller.boundary(false)
            TimingCommand.LINE_END -> controller.boundary(true)
            TimingCommand.REWIND -> controller.seekStep(forward = false)
            TimingCommand.FORWARD -> controller.seekStep(forward = true)
            TimingCommand.SLOWER -> controller.stepRate(-.05f)
            TimingCommand.FASTER -> controller.stepRate(.05f)
            TimingCommand.RESET_RATE -> controller.rate(1f)
            TimingCommand.UNDO -> controller.undo()
            TimingCommand.REDO -> controller.undo(redoing = true)
            TimingCommand.PLAY_PAUSE -> Unit
        }
    }

    fun clear() {
        held.values.mapNotNull { it.command.mark }.forEach(controller::cancelPress)
        held.clear()
    }

    private val TimingCommand.mark: TimingMark?
        get() = when (this) {
            TimingCommand.START -> TimingMark.START
            TimingCommand.CONNECT -> TimingMark.CONNECT
            TimingCommand.END -> TimingMark.END
            else -> null
        }
}
