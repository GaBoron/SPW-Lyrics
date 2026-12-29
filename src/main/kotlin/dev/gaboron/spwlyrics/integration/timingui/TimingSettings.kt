package dev.gaboron.spwlyrics.integration.timingui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.moriafly.salt.ui.*
import dev.gaboron.spwlyrics.domain.*
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun TimingSettingsPage(controller: LyricsTimingController,
    openCalibration: () -> Unit, close: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(controller.state.busy, controller.calibration.saving) { focus.requestFocus() }
    Column(Modifier.fillMaxSize().focusRequester(focus).focusGroup().focusable(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        JustifiedRow(startContent = { Text("打轴设置") }, endContent = { DesktopButton("关闭设置", close) },
            verticalAlignment = Alignment.CenterVertically)
        Box(Modifier.weight(1f).fillMaxWidth()) { TimingSettings(controller, openCalibration) }
    }
}

/** Salt item groups keep advanced options out of the transport and capture bars. */
@Composable
@OptIn(UnstableSaltUiApi::class)
internal fun TimingSettings(controller: LyricsTimingController, openCalibration: () -> Unit) {
    LyricsScroll(Modifier.fillMaxSize()) {
        controller.generation?.let { generation ->
            val options = generation.options
            val enabled = !generation.state.busy && !generation.state.paused
            RoundedColumn(paddingValues = PaddingValues(0.dp)) {
                LyricsSectionTitle("自动打轴 · 单曲与批量共用")
                TimingChoiceItem("歌词语言", AutoTimingOptions.languages.keys.toList(), options.language,
                    AutoTimingOptions.languages::getValue, { generation.configure(options.copy(language = it)) }, enabled)
                ItemSwitcher(options.gpu, { generation.configure(options.copy(gpu = it)) },
                    "优先使用 GPU", enabled = enabled, sub = "Windows 使用 DirectML，无法启用时自动改用 CPU。")
                ItemSwitcher(options.separate, { generation.configure(options.copy(separate = it)) },
                    "人声分离", enabled = enabled, sub = "另需下载约 172 MiB。内存不足或处理较慢时可关闭。")
                ItemSwitcher(options.mirrorFirst, { generation.configure(options.copy(mirrorFirst = it)) },
                    "优先使用大陆镜像", enabled = enabled, sub = "GitHub 使用 ghfast.top，Hugging Face 使用 hf-mirror.net，失败时切换来源。")
                ItemContainer {
                    DesktopButton("校验并修复引擎与模型", generation::requestRepair, enabled = enabled)
                }
                generation.state.error?.let { ItemTip(it) }
                if (generation.state.editorPath == null && generation.state.single && generation.state.progress.isNotBlank()) {
                    ItemTip(generation.state.progress)
                }
            }
        }
        TimingInputLatencySettings(controller, openCalibration)
        TimingCaptureSettings(controller)
        TimingControlSettings(controller)
        TimingPronunciationSettings(controller)
    }
}

@OptIn(UnstableSaltUiApi::class)
@Composable
private fun TimingPronunciationSettings(controller: LyricsTimingController) {
    var error by remember { mutableStateOf<String?>(null) }
    RoundedColumn(paddingValues = PaddingValues(0.dp)) {
        ItemSwitcher(controller.controls.showPronunciation, { show ->
            error = runCatching { controller.changeControls(controller.controls.copy(showPronunciation = show)) }
                .exceptionOrNull()?.message
        }, "显示读音", sub = "在日语和韩语原文下显示自动生成的罗马字读音。")
        error?.let { ItemContainer { LyricsStatus(it, error = true) } }
    }
}

@OptIn(UnstableSaltUiApi::class)
@Composable
private fun TimingCaptureSettings(controller: LyricsTimingController) {
    val state = controller.state
    val connect = controller.controls.shortcut(TimingCommand.CONNECT).label
    var offset by rememberSaveable { mutableStateOf(state.options.offsetMs.toString()) }
    RoundedColumn(paddingValues = PaddingValues(0.dp)) {
        ItemSwitcher(state.options.smartFirst, { controller.options(state.options.copy(smartFirst = it)) },
            "智能首词", enabled = !state.busy, sub = "首词第一次按 $connect 只记录词首")
        ItemSwitcher(state.options.smartLast, { controller.options(state.options.copy(smartLast = it)) },
            "智能尾词", enabled = !state.busy, sub = "句尾按 $connect 时不衔接下一句")
        ItemDivider()
        TimingChoiceItem("时间判定", TimingJudge.entries.toList(), state.judge, { it.label }, controller::judge, !state.busy)
        TimingChoiceItem("所选词空拍", (0..16).toList(), state.emptyBeats[state.cursor] ?: 0, { it.toString() },
            controller::emptyBeats, state.cursor != null && !state.busy)
        ItemContainer {
            @OptIn(UnstableSaltUiApi::class)
            JustifiedRow(startContent = { Text("打轴补偿") }, endContent = {
                DesktopField(offset, { value ->
                    if (value.length <= 5 && value.matches(Regex("-?\\d*"))) {
                        offset = value
                        value.toIntOrNull()?.takeIf { it in -2000..2000 }?.let { controller.options(state.options.copy(offsetMs = it)) }
                    }
                }, Modifier.width(130.dp), enabled = !state.busy, suffix = "ms",
                    invalid = offset.toIntOrNull()?.let { it !in -2000..2000 } ?: true)
            }, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically)
        }
        ItemTip("正补偿让记录时间延后；空拍用于拖长音。")
    }
}

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun <T> TimingChoiceItem(text: String, choices: List<T>, selected: T, title: (T) -> String,
    select: (T) -> Unit, enabled: Boolean) {
    ItemContainer {
        JustifiedRow(startContent = { Text(text) }, endContent = {
            LyricsMenu(title(selected), choices, selected, title, select, enabled = enabled)
        }, verticalAlignment = Alignment.CenterVertically)
    }
}
