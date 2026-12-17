package dev.gaboron.spwlyrics.integration.workspace

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import dev.gaboron.spwlyrics.integration.SpwLyricsActions
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.RoundedColumn
import com.moriafly.salt.ui.ItemContainer
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text

/** Page surfaces stay clear; only Salt's grouped items provide a translucent material. */
@Composable
internal fun LyricsSection(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    RoundedColumn(modifier, paddingValues = PaddingValues(0.dp), content = content)
}

@Composable
internal fun LyricsSectionTitle(text: String) {
    ItemContainer { Text(text, color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub) }
}

/** Match row backgrounds' full width and leave their rounded edges clear of separator strokes. */
@Composable
internal fun LyricsListDivider() {
    ItemDivider(Modifier.padding(vertical = 2.dp), startIndent = 0.dp)
}

@Composable
internal fun LyricsScroll(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Box(modifier) {
        Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

@Composable
internal fun LyricsStatus(text: String, error: Boolean = false) {
    if (error) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, Modifier.weight(1f, fill = false), color = SaltTheme.colors.error, style = SaltTheme.textStyles.sub)
            ExportLogsLink()
        }
    } else Text(text, color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub)
}

@Composable
internal fun ExportLogsLink() {
    Text("导出日志", Modifier.clickable(role = Role.Button, onClick = SpwLyricsActions::exportLogs)
        .padding(horizontal = 4.dp, vertical = 3.dp), color = SaltTheme.colors.highlight, style = SaltTheme.textStyles.sub)
}

@Composable
internal fun LyricsActionBar(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

/** Short windows scroll the page instead of squeezing controls into the player or a zero-height list. */
@Composable
internal fun LyricsViewport(modifier: Modifier, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier) {
        if (maxHeight < 420.dp) LyricsScroll(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(420.dp)) { content() }
        } else content()
    }
}
