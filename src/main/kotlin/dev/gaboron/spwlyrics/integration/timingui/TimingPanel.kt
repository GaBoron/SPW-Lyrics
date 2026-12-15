package dev.gaboron.spwlyrics.integration.timingui

import androidx.compose.animation.*
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.*
import dev.gaboron.spwlyrics.application.TimingPlaybackIndex
import dev.gaboron.spwlyrics.domain.TimingCommand
import dev.gaboron.spwlyrics.integration.workspace.*
import dev.gaboron.spwlyrics.integration.generationui.GenerationFeedback
import dev.gaboron.spwlyrics.integration.generationui.GenerationPhase
import kotlinx.coroutines.isActive

private enum class TimingToolView { LYRICS, SETTINGS, CALIBRATION }

@Composable
internal fun TimingPanel(controller: LyricsTimingController, controlsModifier: Modifier = Modifier) {
    val state = controller.state
    val focus = remember { FocusRequester() }
    val keyboard = remember(controller) { TimingKeyboard(controller) }
    var keyboardActive by remember { mutableStateOf(false) }
    var focusRequest by remember { mutableIntStateOf(0) }
    var tool by remember { mutableStateOf(TimingToolView.LYRICS) }
    var spectrum by rememberSaveable { mutableStateOf(false) }
    var follow by rememberSaveable { mutableStateOf(false) }
    TimingKeyDispatch(keyboardActive && tool == TimingToolView.LYRICS, keyboard::clear, keyboard::event)
    val list = rememberLazyListState()
    LaunchedEffect(controller, controller.generation?.background?.drafts, controller.generation?.state?.busy,
        controller.canStartTiming, controller.audioPath, tool) {
        if (tool == TimingToolView.LYRICS) controller.applyPendingDraft()
    }
    LaunchedEffect(controller.selectionRevision) { follow = false }
    // Wait until pointer/button focus and navigation composition settle before enabling shortcuts.
    LaunchedEffect(tool, focusRequest) {
        if (tool == TimingToolView.LYRICS) { withFrameNanos { }; keyboard.clear(); focus.requestFocus() }
    }
    val index = remember(state.lines) { TimingPlaybackIndex(state.lines) }
    val playing = controller.playback?.let { index.at(it.positionMs) } ?: dev.gaboron.spwlyrics.application.PlayingTimingWords()
    LaunchedEffect(controller) { while (isActive) { controller.poll(); controller.calibration.poll(); withFrameNanos { } } }
    DisposableEffect(controller) { onDispose { keyboard.clear(); controller.leave(); controller.spectrum.cancel(); controller.calibration.stop() } }
    ProvideControlSize(ControlSize.Small) {
        Column(Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown && it.key == Key.Escape && tool != TimingToolView.LYRICS) {
                controller.calibration.stop(); tool = TimingToolView.LYRICS; true
            } else false
        }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AnimatedVisibility(tool == TimingToolView.LYRICS, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                RoundedColumn(modifier = controlsModifier, paddingValues = PaddingValues(0.dp)) {
                    TimingTransport(controller) { focusRequest++ }
                    ItemDivider()
                    TimingCaptureControls(controller, keyboardActive, { focusRequest++ },
                        { tool = TimingToolView.SETTINGS },
                        follow, { follow = !follow }, spectrum, { spectrum = !spectrum })
                }
            }
            controller.generation?.let { generation ->
                if (tool == TimingToolView.LYRICS && generation.state.single &&
                    (generation.state.busy || generation.state.editorPath == controller.audioPath?.toString())) {
                    GenerationFeedback(generation)
                } else if (generation.state.paused || generation.state.phase == GenerationPhase.GENERATING) {
                    LyricsStatus("批量打轴队列正在使用引擎，请在批量管理中查看。")
                }
            }
            LyricsPageTransition(tool, { it.ordinal }, Modifier.weight(1f).fillMaxWidth()) { page ->
                when (page) {
                    TimingToolView.SETTINGS -> TimingSettingsPage(controller,
                        { tool = TimingToolView.CALIBRATION }, { tool = TimingToolView.LYRICS })
                    TimingToolView.CALIBRATION -> TimingCalibrationPanel(controller) { controller.calibration.stop(); tool = TimingToolView.SETTINGS }
                    TimingToolView.LYRICS -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TimingWordGrid(controller, playing, follow, { focusRequest++ }, Modifier.weight(1f).fillMaxWidth()
                            .focusRequester(focus).onFocusChanged { keyboardActive = it.hasFocus; if (!it.hasFocus) keyboard.clear() }
                            .focusable(), list)
                        AnimatedVisibility(spectrum, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                            TimingSpectrumPanel(controller, follow, playing, { focus.requestFocus() }, Modifier.fillMaxWidth().height(240.dp))
                        }
                    }
                }
            }
            AnimatedVisibility(tool == TimingToolView.LYRICS, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                LyricsStatus(if (state.error || !state.available) state.message else
                    listOf(TimingCommand.START, TimingCommand.CONNECT, TimingCommand.END, TimingCommand.PLAY_PAUSE)
                        .joinToString("　") { "${controller.controls.shortcut(it).label} ${it.label}" }, state.error)
            }
        }
    }
}
