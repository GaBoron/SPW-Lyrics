package dev.gaboron.spwlyrics.integration.manualui

import androidx.compose.runtime.Composable
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.integration.workspace.LyricsMenu

@Composable
internal fun ManualSourceFilter(
    source: LyricsSource?,
    enabledSources: List<LyricsSource>,
    select: (LyricsSource?) -> Unit,
    enabled: Boolean,
) {
    val visible = enabledSources.filter { it != LyricsSource.LOCAL }
    LyricsMenu(
        source?.displayName ?: "全部来源",
        listOf(null) + visible,
        source?.takeIf { it in visible },
        { it?.displayName ?: "全部来源" },
        select,
        enabled = enabled,
    )
}
