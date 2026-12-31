package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.application.LyricsGeneration
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.TtmlVocalParts
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.workspace.*
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class GenerationPrompt { WRITE, RESTORE }

@Composable
internal fun GenerationPreview(controller: GenerationController, canEdit: Boolean, edit: () -> Unit, modifier: Modifier) {
    val state = controller.state
    val track = state.selected
    val result = state.result
    val audio = state.audioPath
    val editable = audio != null && !state.busy && !state.paused
    var prompt by remember(track?.path, result) { mutableStateOf<GenerationPrompt?>(null) }
    var original by remember(track?.path, result) { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LyricsSection(Modifier.weight(1f).fillMaxWidth()) {
            if (track != null) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (state.sourceName.isNotBlank()) Text(state.sourceName, color = SaltTheme.colors.subText,
                        style = SaltTheme.textStyles.sub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (result != null && state.source != null) {
                LyricsTabs(listOf("生成结果", "原歌词"), if (original) 1 else 0, { original = it == 1 },
                    Modifier.padding(horizontal = 8.dp), compact = true)
            }
            val document = if (original || result == null) state.source else result
            LyricsPageTransition(document, { if (result != null && it === state.source) 1 else 0 }, Modifier.weight(1f).fillMaxWidth()) { lyrics ->
                when {
                    lyrics != null -> {
                        val main by produceState("v1", lyrics) {
                            value = withContext(Dispatchers.Default) {
                                runCatching { TtmlVocalParts.mainAgent(lyrics) }.getOrDefault("v1")
                            }
                        }
                        LyricsDocumentPreview(lyrics.lines, main, lyrics, Modifier.fillMaxSize())
                    }
                    state.phase == GenerationPhase.LOADING -> EmptyWorkspace("正在读取歌词", loading = true)
                    state.paused -> EmptyWorkspace("已暂停", "继续后会从当前歌曲重新生成。", glyph = DesktopGlyph.Waveform)
                    state.phase == GenerationPhase.GENERATING -> EmptyWorkspace("正在生成时间轴", loading = true)
                    track == null -> EmptyWorkspace("选择一首歌查看歌词", glyph = DesktopGlyph.Lyrics)
                    else -> EmptyWorkspace("未找到可用歌词", "请先导入歌词或放置同名歌词文件。", glyph = DesktopGlyph.Lyrics)
                }
            }
        }
        if (track != null && !state.busy && !state.paused) LyricsActionBar {
            if (state.canRestore) DesktopButton("还原备份", { prompt = GenerationPrompt.RESTORE },
                enabled = editable, glyph = DesktopGlyph.Undo)
            if (result == null) {
                DesktopButton("手动搜索歌词", edit, glyph = DesktopGlyph.Search, enabled = canEdit)
            } else {
                DesktopButton("手动校对", edit, glyph = DesktopGlyph.Edit,
                    enabled = editable && !original && canEdit && result.rawTtml != null)
                DesktopButton("写入歌词", { prompt = GenerationPrompt.WRITE }, primary = true,
                    enabled = editable && !original, loading = state.phase == GenerationPhase.SAVING)
            }
        }
        val unresolved = remember(result) {
            result?.lines?.count { !it.sourceCredit && !it.background && it.text.isNotBlank() && it.words.isEmpty() } ?: 0
        }
        if (result != null && !original && (unresolved > 0 || state.estimatedRows.isNotEmpty())) {
            LyricsStatus(timingSummary(state.estimatedRows, unresolved))
        }
        if (result != null && !canEdit) LyricsStatus("请先完成元数据编辑页的操作，再手动校对。")
    }
    if (audio == null || !editable) return
    when (prompt) {
        GenerationPrompt.WRITE -> GenerationWriteDialog(audio, { prompt = null }) { format, embedded ->
            prompt = null
            controller.save(format, embedded)
        }
        GenerationPrompt.RESTORE -> GenerationRestoreDialog(audio.toString(), { prompt = null }) {
            prompt = null
            controller.restore()
        }
        null -> Unit
    }
}

private val outputFormats = listOf(MetadataLyricsFormat.TTML, MetadataLyricsFormat.SPL, MetadataLyricsFormat.ENHANCED_LRC)

@Composable
private fun GenerationWriteDialog(audio: Path, dismiss: () -> Unit, write: (MetadataLyricsFormat, Boolean) -> Unit) {
    var format by remember { mutableStateOf(MetadataLyricsFormat.TTML) }
    var embedded by remember { mutableStateOf(false) }
    val extension = LyricsGeneration.extension(format)
    val path = if (embedded) audio else audio.resolveSibling(audio.fileName.toString().substringBeforeLast('.') + "." + extension)
    DesktopDialog(dismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("确认写入生成的歌词")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LyricsMenu("写入格式：${format.label}", outputFormats, format, { it.label }, { format = it })
                DesktopCheck(embedded, { embedded = !embedded }, true, "写入内嵌歌词")
            }
            Text(path.toString())
            LyricsStatus(if (embedded) "将备份并替换此曲的内嵌歌词，不修改外置文件。"
                else "将写入同名外置歌词；已有文件会先备份再覆盖，不修改歌曲文件。")
            if (format != MetadataLyricsFormat.TTML) LyricsStatus("对唱、背景人声和注音标记可能丢失。如需保留，请使用 TTML。")
            LyricsActionBar {
                DesktopButton("取消", dismiss)
                DesktopButton("确认写入", { write(format, embedded) }, primary = true)
            }
        }
    }
}

@Composable
private fun GenerationRestoreDialog(path: String, dismiss: () -> Unit, restore: () -> Unit) {
    DesktopDialog(dismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("还原这首歌的歌词？")
            Text(path)
            LyricsStatus("本工具写入过的内嵌歌词和外置歌词都会还原到首次写入前的状态。原先不存在的外置歌词将移出歌曲目录。")
            LyricsActionBar {
                DesktopButton("取消", dismiss)
                DesktopButton("确认还原", restore, primary = true)
            }
        }
    }
}
