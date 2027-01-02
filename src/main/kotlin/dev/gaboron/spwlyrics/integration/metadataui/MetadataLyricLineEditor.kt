package dev.gaboron.spwlyrics.integration.metadataui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget
import dev.gaboron.spwlyrics.integration.workspace.LyricsDisclosure
import dev.gaboron.spwlyrics.integration.workspace.LyricsStatus

@Composable
internal fun MetadataLyricLineEditor(controller: MetadataEditorController, modifier: Modifier) {
    val state = controller.state
    val count = state.selectedLineIds.size
    val line = state.selectedLineId?.takeIf { count == 1 }?.let(state::line)
    val enabled = !state.busy && count > 0
    val scroll = rememberScrollState()
    Box(modifier.tutorialTarget(MetadataTutorialTarget.LINE)) {
        Column(Modifier.fillMaxSize().padding(end = 12.dp).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(if (line != null) "第 ${state.lineNumbers[line.id]} 句" else "已选 $count 句",
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            MetadataLineVoice(controller, enabled)
            LyricsDisclosure(count > 1) {
                MetadataSelectedTiming(controller, enabled)
            }
            if (line != null) {
                MetadataLineTiming(line, controller, enabled)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("歌词正文", fontSize = 12.sp, color = DesktopColors.Muted)
                    MetadataTextArea(controller.state.lineText(line.id), { value -> controller.editLine { it.copy(text = value, words = emptyList()) } }, Modifier.fillMaxWidth().height(62.dp),
                        enabled = enabled, placeholder = "输入这一句歌词")
                }
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("翻译", fontSize = 12.sp, color = DesktopColors.Muted)
                    MetadataTextArea(line.translation, { value -> controller.editLine { it.copy(translation = value) } },
                        Modifier.fillMaxWidth().height(64.dp), enabled = enabled, placeholder = "添加翻译")
                }
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("音译", fontSize = 12.sp, color = DesktopColors.Muted)
                    MetadataTextArea(line.romanization, { value -> controller.editLine { it.copy(romanization = value) } },
                        Modifier.fillMaxWidth().height(64.dp), enabled = enabled, placeholder = "添加音译")
                }
                if (line.words.isNotEmpty()) MetadataWordEditor(line, controller, enabled)
            } else if (count == 0) LyricsStatus("选择歌词后编辑属性。")
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}
