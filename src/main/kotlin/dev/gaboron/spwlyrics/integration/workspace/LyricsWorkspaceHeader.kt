package dev.gaboron.spwlyrics.integration.workspace

import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.*
import dev.gaboron.spwlyrics.integration.composeui.*

@Composable
internal fun LyricsWorkspaceHeader(page: LyricsToolPage, compact: Boolean, select: (LyricsToolPage) -> Unit, close: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showTitle = !compact && maxWidth >= 600.dp
        Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 40.dp else 52.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            androidx.compose.animation.AnimatedVisibility(showTitle, enter = fadeIn() + expandHorizontally(),
                exit = fadeOut() + shrinkHorizontally()) {
                Text("歌词管理", style = SaltTheme.textStyles.largeTitle)
            }
            LyricsTabs(LyricsToolPage.entries.map { it.title }, page.ordinal, { select(LyricsToolPage.entries[it]) },
                Modifier.weight(1f), compact = compact)
            ProvideControlSize(if (compact) ControlSize.Small else ControlSize.Regular) {
                DesktopButton("退出", close, glyph = DesktopGlyph.Exit)
            }
        }
    }
}
