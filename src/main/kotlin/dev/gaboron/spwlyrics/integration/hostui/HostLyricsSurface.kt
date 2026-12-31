@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)
package dev.gaboron.spwlyrics.integration.hostui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.gaboron.spwlyrics.integration.generationui.GenerationDock
import dev.gaboron.spwlyrics.integration.generationui.GenerationSetup
import dev.gaboron.spwlyrics.integration.generationui.dockTitle
import dev.gaboron.spwlyrics.integration.workspace.LocalReducedMotion
import dev.gaboron.spwlyrics.integration.workspace.LyricsTransition
import dev.gaboron.spwlyrics.integration.workspace.LyricsWorkspace
import dev.gaboron.spwlyrics.integration.workspace.prefersReducedMotion

/** Retain the host composition/state while hiding its page ink beneath the transparent workspace. */
@Composable
internal fun HostLyricsSurface(bridge: HostUiBridge, workspace: LyricsWorkspace) {
    // Compose the destination while the player recedes so its fade can overlap the sheet motion.
    val visibleSession = workspace.session
    val active = visibleSession != null
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().drawWithContent { if (!active) drawContent() }
            .focusProperties { canFocus = !active }
            .pointerInput(active) {
                if (active) awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
            .then(if (active) Modifier.clearAndSetSemantics {} else Modifier)) {
            bridge.HostPage()
            bridge.capture(currentComposer)
        }
        val task = workspace.dockTitle()
        // Keep the collapsed task control in its own row above the player, outside editor actions.
        val clearance = if (active && task != null) 64.dp else 0.dp
        val reduced = remember(visibleSession, task != null) {
            prefersReducedMotion()
        }
        CompositionLocalProvider(LocalReducedMotion provides reduced) {
            LyricsTransition(visibleSession, Modifier.fillMaxSize().padding(bottom = clearance), initialValue = null) { session ->
                if (session != null) HostLyricsPage(workspace, session, bridge::back)
            }
            if (task != null) GenerationDock(workspace, task, Modifier.align(Alignment.BottomEnd))
            GenerationSetup(workspace.generation)
        }
    }
}
