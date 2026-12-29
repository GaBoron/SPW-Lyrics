package dev.gaboron.spwlyrics.integration.metadataui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import dev.gaboron.spwlyrics.integration.composeui.DesktopColors
import dev.gaboron.spwlyrics.integration.composeui.DesktopTextArea

@Composable
internal fun MetadataTextArea(
    value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, placeholder: String = "", invalid: Boolean = false, growWithContent: Boolean = false,
) {
    DesktopTextArea(value, onChange, modifier, enabled, placeholder, invalid, growWithContent)
}

@Composable
internal fun LyricsSourceArea(
    value: String, onChange: (String) -> Unit, modifier: Modifier,
    enabled: Boolean, placeholder: String, invalid: Boolean = false,
) {
    val dark = DesktopColors.Surface.luminance() < 0.4f
    DesktopTextArea(value, onChange, modifier, enabled, placeholder, invalid,
        visualTransformation = remember(dark) { LyricsHighlighting(dark) })
}
