package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*

private val languages = mapOf("auto" to "自动识别", "zh" to "中文", "ja" to "日语", "en" to "英语", "ko" to "韩语")
private val checkedSongs = listSaver<Set<String>, String>(save = { it.toList() }, restore = { it.toSet() })

@Composable
internal fun GenerationContent(controller: GenerationController, canEdit: Boolean, edit: () -> Unit) {
    val state = controller.state
    var language by rememberSaveable { mutableStateOf("auto") }
    var separate by rememberSaveable { mutableStateOf(false) }
    var checked by rememberSaveable(stateSaver = checkedSongs) { mutableStateOf(emptySet<String>()) }
    var filter by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    var detail by rememberSaveable { mutableStateOf(false) }
    var setup by remember { mutableStateOf(false) }
    val editable = !state.busy && !state.paused
    val prepared = if (separate) state.separationReady else state.ready
    val selected = remember(state.tracks, checked) { state.tracks.filter { it.path in checked } }
    val generate = {
        val tracks = selected.ifEmpty { listOfNotNull(state.selected) }
        controller.generate(tracks, language, separate)
    }
    Column(Modifier.fillMaxSize().onPreviewKeyEvent {
        if (editable && it.type == KeyEventType.KeyDown && it.key == Key.F5) { controller.load(); true } else false
    }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LyricsStatus("为已有歌词自动打轴。可读取内嵌或同名 TTML、SPL、LRC，生成后先预览，确认写入才会修改文件。")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DesktopButton("当前歌曲", { checked = emptySet(); controller.current(); detail = true }, enabled = editable, glyph = DesktopGlyph.Lyrics)
            DesktopButton("刷新音乐库", controller::load, enabled = editable, loading = state.phase == GenerationPhase.LOADING,
                glyph = DesktopGlyph.Refresh)
            LyricsMenu("语言：${languages.getValue(language)}", languages.keys.toList(), language,
                { languages.getValue(it) }, { language = it }, enabled = editable)
            DesktopCheck(separate, { separate = !separate }, editable, "人声分离")
            when {
                state.phase == GenerationPhase.GENERATING || state.paused -> {
                    DesktopButton(if (state.paused) "继续" else "暂停",
                        { if (state.paused) controller.resume() else controller.pause() }, primary = true)
                    DesktopButton("停止生成", controller::cancel)
                }
                state.phase == GenerationPhase.PREPARING -> DesktopButton("取消准备", controller::cancel)
                !prepared -> DesktopButton(if (state.ready) "准备分离模型" else "准备引擎", { setup = true },
                    enabled = editable, primary = true)
                else -> DesktopButton(if (selected.isEmpty()) "生成本曲" else "生成所选 ${selected.size} 首", generate,
                    enabled = editable && (selected.isNotEmpty() || state.source != null && state.selected != null),
                    primary = true, glyph = DesktopGlyph.Waveform)
            }
        }
        GenerationFeedback(state)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val list: @Composable (Modifier) -> Unit = { modifier ->
                GenerationTrackList(state, checked, { checked = it }, filter, { filter = it }, listState, {
                    controller.select(it)
                    detail = true
                }, modifier)
            }
            if (maxWidth >= 900.dp) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                list(Modifier.weight(1f).fillMaxHeight())
                GenerationPreview(controller, canEdit, edit, Modifier.weight(1.05f).fillMaxHeight())
            } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LyricsTabs(listOf("歌曲列表", "歌词预览"), if (detail) 1 else 0, { detail = it == 1 }, compact = true)
                LyricsPageTransition(detail, { if (it) 1 else 0 }, Modifier.weight(1f).fillMaxWidth()) { preview ->
                    if (preview) GenerationPreview(controller, canEdit, edit, Modifier.fillMaxSize()) else list(Modifier.fillMaxSize())
                }
            }
        }
    }
    if (setup && editable) GenerationSetup(separate, { setup = false }) {
        setup = false
        controller.prepare(separate)
    }
}

@Composable
private fun GenerationFeedback(state: GenerationState) {
    val queue = state.phase == GenerationPhase.GENERATING || state.paused
    val total = state.completed + state.remaining
    val progress by animateFloatAsState(if (total == 0) 0f else state.completed.toFloat() / total,
        tween(300), label = "generation progress")
    LyricsLayoutTransition(queue, Modifier.fillMaxWidth()) { running ->
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.weight(1f)) {
                    val message = state.error ?: state.progress.ifBlank {
                        when (state.phase) {
                            GenerationPhase.LOADING -> "正在读取…"
                            GenerationPhase.PREPARING -> "正在准备本地引擎…"
                            GenerationPhase.GENERATING -> "正在生成：${state.selected?.title.orEmpty()}"
                            GenerationPhase.SAVING -> "正在写入歌词…"
                            GenerationPhase.RESTORING -> "正在还原歌词…"
                            GenerationPhase.IDLE -> when {
                                state.paused -> "已暂停生成"
                                state.ready -> "本地引擎已就绪"
                                else -> "首次使用需下载本地引擎和模型。"
                            }
                        }
                    }
                    DesktopTooltip(message) {
                        Text(message, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            color = if (state.error != null) SaltTheme.colors.error else SaltTheme.colors.subText,
                            style = SaltTheme.textStyles.sub)
                    }
                }
                if (running) LyricsStatus("${if (state.paused) "已暂停 · " else ""}${state.completed} / $total 首")
            }
            if (running) Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(SaltTheme.colors.stroke)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(SaltTheme.colors.highlight))
            }
        }
    }
}

@Composable
private fun GenerationSetup(separate: Boolean, dismiss: () -> Unit, prepare: () -> Unit) {
    DesktopDialog(dismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("准备本地打轴引擎")
            Text("需要 uv 或 Python 3.11–3.13。首次使用会从 PyPI 安装推理依赖，并下载 MMS-FA INT8 模型（约 303 MB，CC BY-NC 4.0，仅限非商业用途）。")
            if (separate) Text("人声分离还需 MDX 模型（约 64 MB）。")
            LyricsStatus("已安装的模型可复用。音频和歌词仅在本地处理。")
            LyricsActionBar {
                DesktopButton("取消", dismiss)
                DesktopButton("下载并准备", prepare, primary = true)
            }
        }
    }
}
