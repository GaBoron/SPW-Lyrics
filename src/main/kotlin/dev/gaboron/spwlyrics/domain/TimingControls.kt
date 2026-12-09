package dev.gaboron.spwlyrics.domain

import java.awt.event.KeyEvent
import java.awt.event.KeyEvent.*

internal data class TimingShortcut(val code: Int, val ctrl: Boolean = false, val shift: Boolean = false) {
    val label: String get() = buildString {
        if (ctrl) append("Ctrl+")
        if (shift) append("Shift+")
        append(when (code) {
            VK_SPACE -> "空格"
            VK_LEFT -> "←"
            VK_RIGHT -> "→"
            VK_UP -> "↑"
            VK_DOWN -> "↓"
            VK_OPEN_BRACKET -> "["
            VK_CLOSE_BRACKET -> "]"
            VK_QUOTE -> "'"
            else -> KeyEvent.getKeyText(code)
        })
    }

    val supported get() = code in VK_A..VK_Z || code in VK_0..VK_9 || code in VK_F1..VK_F12 ||
        code in VK_LEFT..VK_DOWN || code in editableKeys

    private companion object {
        val editableKeys = setOf(VK_SPACE, VK_HOME, VK_END, VK_PAGE_UP, VK_PAGE_DOWN, VK_OPEN_BRACKET, VK_CLOSE_BRACKET,
            VK_QUOTE, VK_COMMA, VK_PERIOD, VK_SLASH, VK_BACK_SLASH, VK_MINUS, VK_EQUALS, VK_SEMICOLON, VK_BACK_QUOTE)
    }
}

internal enum class TimingCommand(val label: String, val default: TimingShortcut) {
    START("词首", TimingShortcut(VK_F)),
    CONNECT("连续轴", TimingShortcut(VK_G)),
    END("词尾", TimingShortcut(VK_H)),
    PREVIOUS_WORD("上一个词", TimingShortcut(VK_A)),
    NEXT_WORD("下一个词", TimingShortcut(VK_D)),
    PREVIOUS_LINE("上一句", TimingShortcut(VK_W)),
    NEXT_LINE("下一句", TimingShortcut(VK_S)),
    SEEK_PREVIOUS_WORD("定位到上一个词", TimingShortcut(VK_R)),
    SEEK_NEXT_WORD("定位到下一个词", TimingShortcut(VK_Y)),
    LINE_START("定位到句首", TimingShortcut(VK_HOME)),
    LINE_END("定位到句尾", TimingShortcut(VK_END)),
    PLAY_PAUSE("播放 / 暂停", TimingShortcut(VK_SPACE)),
    REWIND("快退", TimingShortcut(VK_LEFT)),
    FORWARD("快进", TimingShortcut(VK_RIGHT)),
    SLOWER("降低倍速", TimingShortcut(VK_OPEN_BRACKET)),
    FASTER("提高倍速", TimingShortcut(VK_CLOSE_BRACKET)),
    RESET_RATE("恢复 1×", TimingShortcut(VK_QUOTE)),
    UNDO("撤销", TimingShortcut(VK_Z, ctrl = true)),
    REDO("重做", TimingShortcut(VK_Y, ctrl = true));
}

internal enum class TimingJapaneseMode(val label: String) {
    AUTO("自动识别"), ON("手动启用"), OFF("隐藏")
}

internal data class TimingControls(
    val stepMs: Long = 1000,
    val shortcuts: Map<TimingCommand, TimingShortcut> = emptyMap(),
    val japaneseMode: TimingJapaneseMode = TimingJapaneseMode.AUTO,
) {
    fun shortcut(command: TimingCommand): TimingShortcut = shortcuts[command] ?: command.default

    fun command(key: TimingShortcut): TimingCommand? =
        TimingCommand.entries.firstOrNull { shortcut(it) == key }
            ?: TimingCommand.REDO.takeIf { it !in shortcuts && key == TimingShortcut(VK_Z, ctrl = true, shift = true) }

    fun bind(command: TimingCommand, key: TimingShortcut): TimingControls {
        require(key.supported) { "请选择字母、数字、方向键、功能键或常用标点，可与 Ctrl、Shift 组合。" }
        val conflict = this.command(key)
        require(conflict == null || conflict == command) { "此键位已用于「${conflict?.label}」。" }
        val bindings = if (key == command.default) shortcuts - command else shortcuts + (command to key)
        return copy(shortcuts = bindings)
    }

    fun seekTarget(positionMs: Long, durationMs: Long, forward: Boolean): Long {
        val delta = if (forward) stepMs else -stepMs
        return (positionMs + delta).coerceIn(0, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
    }

    val stepLabel get() = formatStep(stepMs)

    companion object {
        val steps = listOf(100L, 250L, 500L, 1000L, 2000L, 5000L, 10_000L)
        fun formatStep(step: Long) = if (step < 1000) "$step 毫秒" else "${step / 1000} 秒"
    }
}
