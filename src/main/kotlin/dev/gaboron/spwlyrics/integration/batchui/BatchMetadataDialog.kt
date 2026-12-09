package dev.gaboron.spwlyrics.integration.batchui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuBackdrop
import dev.gaboron.spwlyrics.application.BatchMetadataOptions
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.domain.AudioMetadataField
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.integration.composeui.DesktopButton
import dev.gaboron.spwlyrics.integration.composeui.DesktopCheck
import dev.gaboron.spwlyrics.integration.composeui.DesktopDialog
import dev.gaboron.spwlyrics.integration.metadataui.MetadataFormatPicker
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget
import dev.gaboron.spwlyrics.integration.workspace.LyricsLayoutTransition
import dev.gaboron.spwlyrics.integration.workspace.LyricsMenu
import dev.gaboron.spwlyrics.integration.workspace.LyricsStatus

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun BatchMetadataDialog(count: Int, dismiss: () -> Unit, start: (BatchMetadataOptions) -> Unit) {
    DesktopDialog(dismiss) {
        // The default menu material samples this layer. SPW 1.20.0 does not expose PopupMenuMaterial enums to plugins.
        PopupMenuBackdrop {
            Box(Modifier.verticalScroll(rememberScrollState())) {
                BatchMetadataOptionsContent(count, dismiss, start)
            }
        }
    }
}

@Composable
internal fun BatchMetadataOptionsContent(count: Int, dismiss: () -> Unit, start: (BatchMetadataOptions) -> Unit) {
    var options by remember { mutableStateOf(BatchMetadataOptions()) }
    val missingParts = options.lyrics && options.lyricsParts.isEmpty()
    Column(Modifier.widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.tutorialTarget(BatchTutorialTarget.OPTIONS), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("向 $count 首歌曲写入哪些数据？")
            LyricsMenu(if (options.fillMissing) "仅补充空数据" else "覆盖所选数据", listOf(true, false), options.fillMissing,
                { if (it) "仅补充空数据" else "覆盖所选数据" }, { options = options.copy(fillMissing = it) })
        }
        Column {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                AudioMetadataField.entries.forEach { field ->
                    DesktopCheck(field in options.fields, {
                        options = options.copy(fields = if (field in options.fields) options.fields - field else options.fields + field)
                    }, true, field.label)
                }
                DesktopCheck(options.cover, { options = options.copy(cover = !options.cover) }, true, "封面")
                DesktopCheck(options.lyrics, { options = options.copy(lyrics = !options.lyrics) }, true, "内嵌歌词")
            }
            AnimatedVisibility(
                visible = options.lyrics,
                enter = expandVertically(tween(220), expandFrom = Alignment.Top) + fadeIn(tween(160, delayMillis = 40)),
                exit = shrinkVertically(tween(220), shrinkTowards = Alignment.Top) + fadeOut(tween(120)),
            ) {
                BatchLyricsOptions(options, Modifier.padding(top = 16.dp)) { options = it }
            }
        }
        LyricsLayoutTransition(options.fillMissing) { fillMissing ->
            LyricsStatus(if (fillMissing) "只补充歌曲中为空的数据，保留已有内容。来源未提供的字段不会清空。"
                else "仅覆盖勾选的数据，其他标签保留。来源未提供的字段不会清空。")
        }
        LyricsStatus("自动匹配不可靠的歌曲会跳过；保留已有的单曲手动选择。写入后需重新扫描曲库。")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            DesktopButton("取消", dismiss)
            DesktopButton("开始写入", { start(options) }, enabled = options.hasSelection && !missingParts, primary = true)
        }
    }
}

@Composable
private fun BatchLyricsOptions(options: BatchMetadataOptions, modifier: Modifier, update: (BatchMetadataOptions) -> Unit) {
    val enabled = options.lyrics
    Column(modifier) {
        MetadataFormatPicker(options.lyricsFormat, { update(options.copy(lyricsFormat = it)) }, enabled = enabled)
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((part, label) in listOf(LyricsPart.ORIGINAL to "原文", LyricsPart.ROMANIZATION to "音译", LyricsPart.TRANSLATION to "翻译")) {
                val checked = part in options.lyricsParts
                DesktopCheck(checked, {
                    val parts = if (checked) options.lyricsParts - part else options.lyricsParts + part
                    update(options.copy(lyricsParts = parts))
                }, enabled, label)
            }
        }
        val missingParts = options.lyricsParts.isEmpty()
        val warning = when {
            missingParts -> "请至少选择一项歌词内容。"
            options.lyricsFormat == MetadataLyricsFormat.LRC ->
                "LRC 会把逐字时间转为逐行时间，省略行结束时间和注音标记，并将对唱、背景人声保存为普通歌词行。"
            options.lyricsFormat != MetadataLyricsFormat.TTML ->
                "${options.lyricsFormat.label} 会将对唱、背景人声保存为普通歌词行，省略注音标记，逐字停顿可能改变。"
            LyricsPart.ORIGINAL !in options.lyricsParts ->
                "未勾选原文时，音译和翻译使用原行时间，原有逐字时间和注音标记不会保留。"
            else -> null
        }
        LyricsLayoutTransition(warning to missingParts) { (message, error) ->
            // Keep the gap inside the transition so it grows and shrinks with the warning.
            if (message != null) Box(Modifier.padding(top = 8.dp)) { LyricsStatus(message, error) }
        }
    }
}
