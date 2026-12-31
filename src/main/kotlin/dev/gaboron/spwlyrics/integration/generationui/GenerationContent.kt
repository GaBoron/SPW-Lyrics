package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.application.generation.AlignmentPreview
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.generationengine.byteSize
import dev.gaboron.spwlyrics.integration.workspace.*
import kotlinx.coroutines.delay

@Composable
internal fun GenerationSetup(controller: GenerationController) {
    val state = controller.state
    if (state.phase != GenerationPhase.CONFIRM) return
    DesktopDialog(controller::cancel) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("下载自动打轴组件？")
            state.missing.forEach { Text("${it.label} · ${byteSize(it.size)}") }
            LyricsStatus("音频和歌词只在本机处理。下载与打轴进度可在页面右下角查看。")
            LyricsStatus(if (controller.options.mirrorFirst) "优先使用 ghfast.top 和 hf-mirror.net，Windows 运行库使用 NuGet，失败后切换来源。"
                else "优先使用官方源，失败后尝试备用来源。")
            LyricsActionBar {
                DesktopButton("取消", controller::cancel)
                DesktopButton("下载并继续", controller::prepare, primary = true)
            }
        }
    }
}

@Composable
internal fun GenerationFeedback(controller: GenerationController) {
    val state = controller.state
    val queue = state.phase == GenerationPhase.GENERATING || state.paused && !state.busy
    val editing = state.phase == GenerationPhase.EDITING
    val message = state.error ?: state.progress.ifBlank {
        when {
            editing -> "正在读取歌词…"
            queue -> "正在自动打轴…"
            state.busy -> "正在处理…"
            else -> return
        }
    }
    var showLast by remember(state.line) { mutableStateOf(true) }
    LaunchedEffect(state.phase, state.line) {
        if (state.phase == GenerationPhase.IDLE && state.single) {
            delay(1400)
            showLast = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val detail = listOfNotNull(
                if (queue) "${state.completed} / ${state.completed + state.remaining} 首 · ${state.selected?.title.orEmpty()}" else null,
                state.device.takeIf { it.isNotBlank() }, message,
            ).joinToString("　")
            Box(Modifier.weight(1f)) {
                DesktopTooltip(detail) {
                    Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = SaltTheme.textStyles.sub, color = if (state.error == null) SaltTheme.colors.subText else SaltTheme.colors.error)
                }
            }
            if (state.error != null || !state.busy && !state.single && GenerationStatus.FAILED in state.statuses.values) {
                ExportLogsLink()
            }
            if (queue) DesktopButton(if (state.paused) "继续" else "暂停",
                { if (state.paused) controller.resume() else controller.pause() }, enabled = !state.paused || !state.busy)
            if (state.phase == GenerationPhase.PREPARING) DesktopButton("取消下载", controller::cancel)
            if (queue || editing) DesktopButton("停止打轴", controller::cancel)
        }
        if (editing || queue || state.single && state.error == null && showLast) {
            state.line?.let { line -> key(state.selected?.path, state.editorPath) { SplitPreview(line) } }
        }
    }
}

/** Each update contains a real acoustic match. The next line never waits for an animation. */
@Composable
private fun SplitPreview(line: AlignmentPreview) {
    val reduced = LocalReducedMotion.current
    val reveal = remember(line, reduced) { Animatable(if (reduced) 1f else 0f) }
    if (!reduced) LaunchedEffect(line) { reveal.animateTo(1f, tween(300, easing = LinearEasing)) }
    val accent = SaltTheme.colors.highlight
    val fraction by animateFloatAsState(
        (line.index + 1f) / line.count.coerceAtLeast(1),
        progressMotion(),
        label = "alignment progress",
    )
    Canvas(Modifier.fillMaxWidth().height(3.dp).background(SaltTheme.colors.stroke)) {
        drawRect(accent, size = size.copy(width = size.width * fraction.coerceIn(0f, 1f)))
    }
    FlowRow(Modifier.fillMaxWidth().heightIn(min = 32.dp, max = 72.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), maxLines = 2) {
        // Keep one text layer throughout so letters never cross-fade over their own split positions.
        line.words.forEachIndexed { index, word ->
            val delay = .35f * index / line.words.size
            val part = FastOutSlowInEasing.transform(((reveal.value - delay) / .65f).coerceIn(0f, 1f))
            Text(word.text, Modifier.padding(end = 4.dp * part)
                .background(accent.copy(alpha = .14f * part), RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp * part, vertical = 3.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun GenerationResults(controller: GenerationController, canEdit: Boolean, edit: () -> Unit, back: () -> Unit) {
    val state = controller.state
    var filter by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    var detail by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DesktopButton("返回批量管理", back)
            LyricsStatus("选择歌曲预览打轴草稿，确认写入后才会修改文件。")
        }
        GenerationFeedback(controller)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val tracks: @Composable (Modifier) -> Unit = { modifier ->
                GenerationTrackList(state, filter, { filter = it }, list, {
                    controller.select(it)
                    detail = true
                }, modifier)
            }
            if (maxWidth >= 900.dp) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                tracks(Modifier.weight(1f).fillMaxHeight())
                GenerationPreview(controller, canEdit, edit, Modifier.weight(1.05f).fillMaxHeight())
            } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LyricsTabs(listOf("歌曲列表", "歌词预览"), if (detail) 1 else 0, { detail = it == 1 }, compact = true)
                LyricsPageTransition(detail, { if (it) 1 else 0 }, Modifier.weight(1f).fillMaxWidth()) { preview ->
                    if (preview) GenerationPreview(controller, canEdit, edit, Modifier.fillMaxSize()) else tracks(Modifier.fillMaxSize())
                }
            }
        }
    }
}
