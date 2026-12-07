package dev.gaboron.spwlyrics.integration.manualui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupActionMenu
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.availableParts
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph
import dev.gaboron.spwlyrics.integration.composeui.DesktopIcon
import dev.gaboron.spwlyrics.integration.composeui.DesktopTooltip
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun ManualApplyLyrics(controller: ManualSearchController) {
    val state = controller.state
    val document = state.document
    val available = remember(document) { document?.availableParts().orEmpty() }
    val defaults = controller.defaultContent
    val defaultSelection = defaults.availableIn(available)
    val applied = state.appliedContentIn(available)
    val defaultApplied = applied == defaultSelection
    val enabled = state.canMutate && available.isNotEmpty()
    var open by remember(state.selected?.candidate?.remoteId, state.selected?.candidate?.source) { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<LyricsPart>()) }
    val colors = SaltTheme.colors
    val ink = if (enabled) colors.onHighlight else colors.subText.copy(alpha = .6f)
    val actionInk = if (defaultApplied && enabled) ink.copy(alpha = .7f) else ink
    val background = if (enabled) colors.highlight else colors.highlight.copy(alpha = .16f)

    Box(Modifier.tutorialTarget(ManualTutorialTarget.APPLY)) {
        DesktopTooltip("仅更改当前歌曲使用的歌词，不修改歌曲文件") {
            Row(Modifier.clip(CircleShape).background(background), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.clickable(enabled = enabled && defaultSelection.parts.isNotEmpty() && !defaultApplied,
                        role = Role.Button) { controller.apply() }
                        .heightIn(min = 32.dp).padding(start = 12.dp, end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DesktopIcon(DesktopGlyph.Check, actionInk)
                    Text(if (defaultApplied) "已应用" else "应用歌词", color = actionInk, maxLines = 1)
                }
                Spacer(Modifier.width(1.dp).height(16.dp).background(ink.copy(alpha = .25f)))
                Box(
                    Modifier.clickable(enabled = enabled, onClickLabel = "选择要应用的歌词内容", role = Role.Button) {
                        selected = applied?.parts ?: defaultSelection.parts
                        open = true
                    }.size(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    DesktopIcon(DesktopGlyph.Dropdown, ink, Modifier.size(14.dp))
                }
            }
        }
        PopupActionMenu(open && enabled, { open = false }) {
            for (part in LyricsPart.entries) {
                val label = when (part) {
                    LyricsPart.ORIGINAL -> "歌词正文"
                    LyricsPart.TRANSLATION -> "翻译"
                    LyricsPart.ROMANIZATION -> "音译"
                }
                toggleItem(
                    text = { Text(label) },
                    checked = part in selected,
                    onCheckedChange = { checked -> selected = if (checked) selected + part else selected - part },
                    enabled = part in available,
                    closeOnClick = false,
                )
            }
            divider()
            item(
                text = { Text("应用所选内容") },
                onClick = { controller.apply(selected) },
                enabled = selected.any { it in available } && defaults.copy(parts = selected).availableIn(available) != applied,
            )
        }
    }
}
