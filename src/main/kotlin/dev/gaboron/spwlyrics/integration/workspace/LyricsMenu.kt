package dev.gaboron.spwlyrics.integration.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.popup.PopupActionMenu
import com.moriafly.salt.ui.popup.PopupMenuDefaults
import com.moriafly.salt.ui.popup.PopupMenuMaterial
import dev.gaboron.spwlyrics.integration.composeui.DesktopButton
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph

@Composable
@OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class)
internal fun <T> LyricsMenu(label: String, choices: List<T>, selected: T, title: (T) -> String,
    select: (T) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, blurBackground: Boolean = false) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        DesktopButton(label, { expanded = true }, enabled = enabled, glyph = DesktopGlyph.Chevron)
        val material = if (blurBackground) PopupMenuMaterial.Blur else PopupMenuMaterial.Glass
        PopupActionMenu(expanded && enabled, { expanded = false }, style = PopupMenuDefaults.style(material)) {
            choices.forEach { choice ->
                radioItem(text = { Text(title(choice)) }, selected = choice == selected, onClick = { select(choice) })
            }
        }
    }
}
