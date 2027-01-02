package dev.gaboron.spwlyrics.integration.metadataui

import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.*
import dev.gaboron.spwlyrics.domain.AudioMetadataField
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.integration.workspace.*
import dev.gaboron.spwlyrics.integration.composeui.DesktopField

@Composable
internal fun MetadataFieldsPanel(controller: MetadataEditorController, modifier: Modifier, includeLyrics: Boolean = false) {
    val state = controller.state
    val inputModifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
    LyricsScroll(modifier) {
        MetadataCoverPanel(controller)
        AudioMetadataField.entries.forEach { field ->
            val target = if (field == AudioMetadataField.TITLE) Modifier.tutorialTarget(MetadataTutorialTarget.FIELDS) else Modifier
            Column(target, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(field.label, color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub)
                val multiple = field in listOf(AudioMetadataField.ARTIST, AudioMetadataField.ALBUM_ARTIST, AudioMetadataField.COMPOSER, AudioMetadataField.LYRICIST, AudioMetadataField.GENRE, AudioMetadataField.COMMENT)
                MetadataImportValue(state.draft[field], state.importBefore?.get(field).orEmpty(),
                    state.importBefore != null, String::isBlank) { value ->
                    if (field == AudioMetadataField.CHORUS) {
                        val (start, end) = TrackChorus.splitRaw(value)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DesktopField(start, { controller.field(field, TrackChorus.joinRaw(it, end)) },
                                Modifier.weight(1f).heightIn(min = 40.dp),
                                enabled = state.loaded != null && !state.busy, placeholder = "开始 01:20.000")
                            DesktopField(end, { controller.field(field, TrackChorus.joinRaw(start, it)) },
                                Modifier.weight(1f).heightIn(min = 40.dp),
                                enabled = state.loaded != null && !state.busy, placeholder = "结束 01:55.000")
                        }
                    } else if (multiple) MetadataTextArea(value, { controller.field(field, it) }, inputModifier,
                        enabled = state.loaded != null && !state.busy, placeholder = "填写${field.label}", growWithContent = true)
                    else DesktopField(value, { controller.field(field, it) }, inputModifier,
                        enabled = state.loaded != null && !state.busy, placeholder = "填写${field.label}")
                }
            }
        }
        if (includeLyrics) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("内嵌歌词", color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub)
            MetadataImportValue(state.draft.lyrics, state.importBefore?.lyrics.orEmpty(),
                state.importBefore != null, String::isBlank) { value ->
                LyricsSourceArea(value, controller::lyrics, Modifier.fillMaxWidth().height(240.dp),
                    enabled = !state.busy, placeholder = "尚无内嵌歌词")
            }
        }
    }
}
