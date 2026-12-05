package dev.gaboron.spwlyrics.integration.hostui

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuScope
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph
import dev.gaboron.spwlyrics.integration.composeui.DesktopIcon

@OptIn(UnstableSaltUiApi::class)
internal fun PopupMenuScope.lyricsToolItem(title: String, glyph: DesktopGlyph, open: () -> Unit) {
    item(
        text = { Text(title) },
        onClick = open,
        leadingIcon = { DesktopIcon(glyph, SaltTheme.colors.text, Modifier.size(16.dp)) },
    )
}
