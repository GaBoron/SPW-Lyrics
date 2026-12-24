package dev.gaboron.spwlyrics.integration.metadataui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.codec.MetadataLyricsExport
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.domain.LyricsDiff
import dev.gaboron.spwlyrics.integration.composeui.DesktopButton
import dev.gaboron.spwlyrics.integration.composeui.DesktopDialog
import dev.gaboron.spwlyrics.integration.workspace.LyricsDiffView
import dev.gaboron.spwlyrics.integration.workspace.LyricsStatus

@Composable
internal fun MetadataWriteDialog(controller: MetadataEditorController) {
    val state = controller.state
    val request = state.pendingWrite ?: return
    val diff = remember(state.originalPreview, state.originalMainAgent, request.document, request.format, state.previewMainAgent) {
        val target = request.document?.let { doc ->
            if (request.format == MetadataLyricsFormat.TTML) doc
            else runCatching { MetadataLyricsImport.preview(MetadataLyricsExport.encode(doc, request.format)) }.getOrNull() ?: doc
        }
        val targetMainAgent = if (request.format == MetadataLyricsFormat.TTML) state.previewMainAgent else "v1"
        if (state.originalPreview == null && target == null) null
        else LyricsDiff.compare(state.originalPreview, target, state.originalMainAgent, targetMainAgent)
    }
    DesktopDialog(controller::cancelWrite) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("确认歌词写入格式")
            Text(request.original.path.fileName.toString())
            MetadataFormatPicker(request.format, controller::format, enabled = !state.busy)
            if (state.error) LyricsStatus(state.status, true)
            if (request.losses.isEmpty()) Text("已选择 ${request.format.label}，可继续写入。")
            else {
                Text("${request.format.label} 无法保留以下信息：")
                request.losses.forEach { Text("· $it") }
                Text("可继续按此格式写入，或改选能保留所需信息的格式。")
            }
            if (diff != null && diff.hasChanges) {
                LyricsDiffView(
                    diff = diff,
                    resetKey = request.original.path to request.format,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                    oldLabel = "文件内原歌词",
                    newLabel = "即将写入",
                    compact = true,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DesktopButton("按 ${request.format.label} 写入", controller::confirmWrite, primary = true)
                DesktopButton("继续编辑", controller::cancelWrite)
            }
        }
    }
}
